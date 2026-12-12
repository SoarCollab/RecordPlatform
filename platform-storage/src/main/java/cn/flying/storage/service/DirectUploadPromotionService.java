package cn.flying.storage.service;

import cn.flying.storage.config.NodeConfig;
import cn.flying.storage.config.StorageProperties;
import cn.flying.storage.core.S3ClientManager;
import cn.flying.storage.core.S3ClientManager.TopologyLease;
import cn.flying.storage.core.S3Monitor;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.CreateBucketRequest;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadBucketRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.NoSuchBucketException;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.S3Exception;

import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

/**
 * Coordinates locked direct-upload verification and multi-replica promotion via conditional copy or bounded streaming.
 */
@Service
public class DirectUploadPromotionService {

    private static final int CLEANUP_DELETE_ATTEMPTS = 3;
    private static final long CLEANUP_DELETE_BACKOFF_MILLIS = 50L;
    private static final Logger log = LoggerFactory.getLogger(DirectUploadPromotionService.class);
    private static final int MAX_DIRECT_UPLOAD_ETAG_LENGTH = 255;
    private static final Pattern PHYSICAL_STORAGE_ID_PATTERN =
            Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$");

    @SuppressWarnings("unused") // Retained for test observability of cancelled stream-abort tasks
    private static final ScheduledThreadPoolExecutor DEADLINE_ABORT_SCHEDULER =
            CrossEndpointStreamer.DEADLINE_ABORT_SCHEDULER;

    private final S3ClientManager clientManager;
    private final S3Monitor s3Monitor;
    private final StorageProperties storageProperties;
    private final ConsistencyRepairService consistencyRepairService;
    private final DegradedWriteTracker degradedWriteTracker;
    private final DirectUploadLockManager lockManager;
    private final DirectUploadStagingTracker stagingTracker;
    private final DirectUploadPromotionReceiptStore receiptStore;
    private final DirectUploadOperationIntentStore operationIntentStore;
    private final ExecutorService uploadExecutor;
    private final MeterRegistry meterRegistry;
    private final CrossEndpointStreamer crossEndpointStreamer;
    private final SameEndpointCopier sameEndpointCopier;

    private final Cache<String, Boolean> bucketExistenceCache = Caffeine.newBuilder()
            .expireAfterWrite(30, TimeUnit.MINUTES)
            .maximumSize(256)
            .build();

    /**
     * Constructs the promotion orchestrator with storage dependencies and bounded upload executor.
     */
    public DirectUploadPromotionService(
            S3ClientManager clientManager,
            S3Monitor s3Monitor,
            StorageProperties storageProperties,
            ConsistencyRepairService consistencyRepairService,
            DegradedWriteTracker degradedWriteTracker,
            DirectUploadLockManager lockManager,
            DirectUploadStagingTracker stagingTracker,
            DirectUploadPromotionReceiptStore receiptStore,
            DirectUploadOperationIntentStore operationIntentStore,
            @Qualifier("storageUploadExecutor") ExecutorService uploadExecutor,
            MeterRegistry meterRegistry
    ) {
        this.clientManager = clientManager;
        this.s3Monitor = s3Monitor;
        this.storageProperties = storageProperties;
        this.consistencyRepairService = consistencyRepairService;
        this.degradedWriteTracker = degradedWriteTracker;
        this.lockManager = lockManager;
        this.stagingTracker = stagingTracker;
        this.receiptStore = receiptStore;
        this.operationIntentStore = operationIntentStore;
        this.uploadExecutor = uploadExecutor;
        this.meterRegistry = meterRegistry;
        this.crossEndpointStreamer = new CrossEndpointStreamer(
                storageProperties, operationIntentStore, meterRegistry);
        this.sameEndpointCopier = new SameEndpointCopier(
                storageProperties, operationIntentStore, meterRegistry, this.crossEndpointStreamer);
    }

    /**
     * Verifies staging content inside the part lock and promotes it to a quorum of final replicas.
     *
     * @param part           trusted part metadata reconstructed by backend
     * @param aggregateDigest whole-file SHA-256 accumulator updated in part order
     * @return verified final object size and ETag
     */
    public DirectUploadPromotionResult promote(
            DirectUploadPartDescriptor part,
            DirectUploadDigestAccumulator aggregateDigest
    ) {
        Objects.requireNonNull(part, "part");
        Objects.requireNonNull(aggregateDigest, "aggregateDigest");
        try (TopologyLease topology = clientManager.acquireTopologyLease()) {
            validateIndependentReplicaTargets(
                    part.targetNodes(),
                    part.requiredQuorum(),
                    "current topology",
                    topology
            );
            try (DirectUploadLockManager.LockHandle ignored = lockManager.acquire(part.stagingDescriptor())) {
                DirectUploadOperationIntentStore.OperationIntent intent =
                        operationIntentStore.beginComplete(part);
                return promoteLocked(part, aggregateDigest, intent, topology);
            }
        }
    }

    /**
     * Idempotently removes staging objects inside the same part lock used by {@link #promote}.
     *
     * @param descriptor staging object identity
     */
    public void abort(DirectUploadStagingDescriptor descriptor) {
        try (DirectUploadLockManager.LockHandle ignored = lockManager.acquire(descriptor)) {
            DirectUploadOperationIntentStore.OperationIntent intent =
                    operationIntentStore.beginAbort(descriptor);
            try (TopologyLease topology = clientManager.acquireTopologyLease()) {
                S3Client client = null;
                RuntimeException providerFailure = null;
                try {
                    client = topology.getClient(descriptor.nodeName());
                    if (client == null) {
                        providerFailure = new IllegalStateException(
                                "storage client unavailable: " + descriptor.nodeName());
                    }
                } catch (RuntimeException e) {
                    providerFailure = e;
                }
                cleanupStagingObjectsAndRetain(descriptor, client, providerFailure, intent);
            }
            incrementOperationMetric("abort", "success");
        } catch (RuntimeException e) {
            incrementOperationMetric("abort", "failure");
            throw e;
        }
    }

    private DirectUploadPromotionResult promoteLocked(
            DirectUploadPartDescriptor part,
            DirectUploadDigestAccumulator aggregateDigest,
            DirectUploadOperationIntentStore.OperationIntent intent,
            TopologyLease topology
    ) {
        Optional<DirectUploadPromotionReceiptStore.PromotionReceipt> receipt =
                receiptStore.findValidated(part);
        if (receipt.isPresent()) {
            return completeFromFinalReplicas(
                    part, aggregateDigest, receipt, false, true, intent, topology);
        }

        S3Client sourceClient = topology.getClient(part.sourceNode());
        if (sourceClient == null) {
            log.warn("Direct-upload staging source client unavailable, trying final replicas: node={}, partIndex={}",
                    part.sourceNode(), part.partIndex());
            return completeFromFinalReplicas(
                    part, aggregateDigest, receipt, false, false, intent, topology);
        }

        long verificationDeadline = newOperationDeadline();
        Optional<HeadObjectResponse> existingSealed = verifyExistingSealed(
                part, sourceClient, aggregateDigest, verificationDeadline, intent);
        if (existingSealed.isPresent()) {
            return promoteVerifiedSealed(part, sourceClient, existingSealed.get(), intent, topology);
        }

        HeadObjectResponse stagingHead;
        try {
            stagingHead = sourceClient.headObject(HeadObjectRequest.builder()
                    .bucket(part.sourceNode())
                    .key(part.stagingObjectName())
                    .overrideConfiguration(DirectUploadTransferSupport.requestOverrideConfiguration(
                            verificationDeadline,
                            "staging HEAD",
                            part.partIndex()))
                    .build());
        } catch (NoSuchKeyException | NoSuchBucketException e) {
            return completeFromFinalReplicas(
                    part, aggregateDigest, receipt, true, false, intent, topology);
        } catch (S3Exception e) {
            if (isMissingObject(e)) {
                return completeFromFinalReplicas(
                        part, aggregateDigest, receipt, true, false, intent, topology);
            }
            log.warn("Failed to read direct-upload staging metadata, trying final replicas: node={}, partIndex={}",
                    part.sourceNode(), part.partIndex(), e);
            return completeFromFinalReplicas(
                    part, aggregateDigest, receipt, false, false, intent, topology);
        } catch (SdkException e) {
            log.warn("Direct-upload staging source unreachable, trying final replicas: node={}, partIndex={}",
                    part.sourceNode(), part.partIndex(), e);
            return completeFromFinalReplicas(
                    part, aggregateDigest, receipt, false, false, intent, topology);
        }

        validateStagingHead(part, stagingHead);
        sameEndpointCopier.sealPublicStaging(part, sourceClient, stagingHead, verificationDeadline, intent);
        HeadObjectResponse sealedHead = headSealedObject(part, sourceClient, verificationDeadline);
        validateSealedHead(part, sealedHead);
        aggregateDigest.commit(crossEndpointStreamer.streamAndVerifyObject(
                sourceClient,
                part.sourceNode(),
                part.stagingDescriptor().sealedObjectName(),
                sealedHead,
                part,
                aggregateDigest,
                verificationDeadline
        ));
        return promoteVerifiedSealed(part, sourceClient, sealedHead, intent, topology);
    }

    private Optional<HeadObjectResponse> verifyExistingSealed(
            DirectUploadPartDescriptor part,
            S3Client sourceClient,
            DirectUploadDigestAccumulator aggregateDigest,
            long verificationDeadline,
            DirectUploadOperationIntentStore.OperationIntent intent
    ) {
        HeadObjectResponse sealedHead;
        try {
            sealedHead = headSealedObject(part, sourceClient, verificationDeadline);
        } catch (NoSuchKeyException | NoSuchBucketException e) {
            return Optional.empty();
        } catch (S3Exception e) {
            if (isMissingObject(e)) {
                return Optional.empty();
            }
            throw e;
        }

        try {
            validateSealedHead(part, sealedHead);
            MessageDigest candidate = crossEndpointStreamer.streamAndVerifyObject(
                    sourceClient,
                    part.sourceNode(),
                    part.stagingDescriptor().sealedObjectName(),
                    sealedHead,
                    part,
                    aggregateDigest,
                    verificationDeadline
            );
            aggregateDigest.commit(candidate);
            incrementOperationMetric("sealed", "reused");
            return Optional.of(sealedHead);
        } catch (IllegalArgumentException invalidSealed) {
            operationIntentStore.verify(intent);
            deleteStagingObject(
                    sourceClient,
                    part.sourceNode(),
                    part.stagingDescriptor().sealedObjectName(),
                    verificationDeadline,
                    part.partIndex()
            );
            incrementOperationMetric("sealed", "invalid_rebuild");
            log.warn("Existing direct-upload sealed object invalid, deleted for rebuild: partIndex={}",
                    part.partIndex(), invalidSealed);
            return Optional.empty();
        }
    }

    private HeadObjectResponse headSealedObject(
            DirectUploadPartDescriptor part,
            S3Client sourceClient,
            long deadlineNanos
    ) {
        return sourceClient.headObject(HeadObjectRequest.builder()
                .bucket(part.sourceNode())
                .key(part.stagingDescriptor().sealedObjectName())
                .overrideConfiguration(DirectUploadTransferSupport.requestOverrideConfiguration(
                        deadlineNanos,
                        "sealed HEAD",
                        part.partIndex()))
                .build());
    }

    private void validateSealedHead(DirectUploadPartDescriptor part, HeadObjectResponse sealedHead) {
        if (sealedHead.contentLength() == null || sealedHead.contentLength() != part.size()) {
            throw new IllegalArgumentException("direct-upload sealed object size mismatch");
        }
        if (sealedHead.eTag() == null || sealedHead.eTag().isBlank()) {
            throw new IllegalArgumentException("direct-upload sealed object ETag is missing");
        }
    }

    private void validateStagingHead(DirectUploadPartDescriptor part, HeadObjectResponse stagingHead) {
        if (stagingHead.contentLength() == null || stagingHead.contentLength() != part.size()) {
            throw new IllegalArgumentException("direct-upload staging object size mismatch");
        }
        if (stagingHead.eTag() == null || stagingHead.eTag().isBlank()) {
            throw new IllegalArgumentException("direct-upload staging object ETag is missing");
        }
        if (!normalizeEtag(stagingHead.eTag()).equals(normalizeEtag(part.eTag()))) {
            throw new IllegalArgumentException("direct-upload staging object ETag mismatch");
        }
    }

    private DirectUploadPromotionResult promoteVerifiedSealed(
            DirectUploadPartDescriptor part,
            S3Client sourceClient,
            HeadObjectResponse sealedHead,
            DirectUploadOperationIntentStore.OperationIntent intent,
            TopologyLease topology
    ) {
        DirectUploadPromotionAttempt attempt = new DirectUploadPromotionAttempt(
                newOperationDeadline(),
                part.partIndex(),
                intent,
                operationIntentStore,
                topology
        );
        List<NodePromotionTask> tasks = new ArrayList<>(part.targetNodes().size());
        try {
            for (String targetNode : part.targetNodes()) {
                NodePromotionTask task = new NodePromotionTask(
                        part, sourceClient, sealedHead, targetNode, attempt);
                tasks.add(task);
                uploadExecutor.execute(task);
            }
        } catch (RejectedExecutionException e) {
            stopAndDrainPromotionTasks(tasks, attempt);
            throw new IllegalStateException("direct-upload promotion executor is saturated", e);
        }

        awaitPromotionTerminalStates(tasks, part, attempt);

        List<NodePromotion> successes = new ArrayList<>();
        List<String> failures = new ArrayList<>();
        for (NodePromotionTask task : tasks) {
            try {
                successes.add(task.result().join());
            } catch (CompletionException | CancellationException e) {
                String failedNode = task.targetNode();
                failures.add(failedNode);
                Throwable failure = unwrapCompletionFailure(e);
                log.warn("Direct-upload final replica promotion failed: targetNode={}, partIndex={}, reason={}",
                        failedNode, part.partIndex(), failure.getMessage());
                log.debug("Direct-upload final replica failure stack: targetNode={}, partIndex={}",
                        failedNode, part.partIndex(), failure);
            }
        }

        topology.runIfCurrent(() -> {
            validateIndependentReplicaTargets(
                    successes.stream().map(NodePromotion::nodeName).toList(),
                    part.requiredQuorum(),
                    "successful final replicas",
                    topology
            );
            if (successes.size() < part.requiredQuorum()) {
                incrementOperationMetric("complete", "quorum_failure");
                throw new IllegalStateException("direct-upload final replica quorum not reached");
            }
            operationIntentStore.verify(intent);
            persistPromotionReceipt(part, successes, intent);
        });

        NodePromotion repairSource = successes.getFirst();
        operationIntentStore.verify(intent);
        trackDegradedWrite(part, successes);
        operationIntentStore.verify(intent);
        scheduleRepairs(part, repairSource.nodeName(), failures);
        operationIntentStore.verify(intent);
        deleteStagingAfterSuccess(part, sourceClient, intent);
        incrementOperationMetric("complete", failures.isEmpty() ? "success" : "partial_success");
        return new DirectUploadPromotionResult(
                repairSource.head().contentLength(),
                repairSource.head().eTag()
        );
    }

    private void awaitPromotionTerminalStates(
            List<NodePromotionTask> tasks,
            DirectUploadPartDescriptor part,
            DirectUploadPromotionAttempt attempt
    ) {
        CompletableFuture<Void> all = CompletableFuture.allOf(
                tasks.stream().map(NodePromotionTask::result).toArray(CompletableFuture[]::new));
        try {
            long remainingNanos = DirectUploadTransferSupport.remainingNanos(attempt.deadlineNanos());
            if (remainingNanos <= 0) {
                throw new TimeoutException("promotion deadline elapsed");
            }
            all.get(remainingNanos, TimeUnit.NANOSECONDS);
        } catch (ExecutionException ignored) {
            // Collect per-task results after all tasks finish.
        } catch (TimeoutException e) {
            stopAndDrainPromotionTasks(tasks, attempt);
            incrementOperationMetric("complete", "timeout");
            throw new IllegalStateException(
                    "direct-upload promotion timed out for part " + part.partIndex(), e);
        } catch (InterruptedException e) {
            stopAndDrainPromotionTasks(tasks, attempt);
            Thread.currentThread().interrupt();
            throw new IllegalStateException("direct-upload promotion interrupted", e);
        }
    }

    private void stopAndDrainPromotionTasks(
            List<NodePromotionTask> tasks,
            DirectUploadPromotionAttempt attempt
    ) {
        attempt.stop();
        tasks.forEach(NodePromotionTask::cancelBeforeStart);
        CompletableFuture.allOf(
                tasks.stream().map(NodePromotionTask::terminal).toArray(CompletableFuture[]::new)
        ).join();
    }

    private NodePromotion promoteToNode(
            DirectUploadPartDescriptor part,
            S3Client sourceClient,
            HeadObjectResponse sealedHead,
            String targetNode,
            DirectUploadPromotionAttempt attempt
    ) {
        attempt.ensureActive("target preparation");
        if (!s3Monitor.isNodeOnline(targetNode)) {
            throw new IllegalStateException("direct-upload target node is offline: " + targetNode);
        }
        S3Client targetClient = requireClient(targetNode, attempt.topology());
        ensureBucketExists(targetClient, targetNode, attempt);

        if (sameEndpointCopier.hasSameEndpoint(part.sourceNode(), targetNode, attempt.topology())) {
            try {
                sameEndpointCopier.copyWithinEndpoint(part, targetClient, sealedHead, targetNode, attempt);
                DirectUploadTransferSupport.incrementTransferMetric(meterRegistry, "server_copy", "success");
            } catch (RuntimeException e) {
                if (sameEndpointCopier.isPreconditionFailure(e)) {
                    DirectUploadTransferSupport.incrementTransferMetric(
                            meterRegistry, "server_copy", "precondition_failure");
                    throw e;
                }
                attempt.ensureActive("server-side copy fallback");
                DirectUploadTransferSupport.incrementTransferMetric(meterRegistry, "server_copy", "fallback");
                log.warn("Same-endpoint copy failed, falling back to bounded streaming: sourceNode={}, targetNode={}, partIndex={}",
                        part.sourceNode(), targetNode, part.partIndex(), e);
                crossEndpointStreamer.streamAcrossEndpoints(
                        part, sourceClient, targetClient, sealedHead, targetNode, attempt);
                DirectUploadTransferSupport.incrementTransferMetric(meterRegistry, "bounded_stream", "success");
            }
        } else {
            crossEndpointStreamer.streamAcrossEndpoints(
                    part, sourceClient, targetClient, sealedHead, targetNode, attempt);
            DirectUploadTransferSupport.incrementTransferMetric(meterRegistry, "bounded_stream", "success");
        }

        attempt.ensureActive("final HEAD");
        HeadObjectResponse finalHead = targetClient.headObject(HeadObjectRequest.builder()
                .bucket(targetNode)
                .key(part.finalObjectName())
                .overrideConfiguration(DirectUploadTransferSupport.requestOverrideConfiguration(
                        attempt.deadlineNanos(),
                        "final HEAD",
                        part.partIndex()))
                .build());
        attempt.ensureActive("final HEAD");
        validateFinalObject(part, finalHead);
        crossEndpointStreamer.streamAndVerifyObjectContent(
                targetClient,
                targetNode,
                part.finalObjectName(),
                finalHead,
                part,
                attempt.deadlineNanos()
        );
        attempt.ensureAuthorized("final content verification");
        return new NodePromotion(targetNode, finalHead);
    }

    private DirectUploadPromotionResult completeFromFinalReplicas(
            DirectUploadPartDescriptor part,
            DirectUploadDigestAccumulator aggregateDigest,
            Optional<DirectUploadPromotionReceiptStore.PromotionReceipt> receipt,
            boolean sourceAbsenceConfirmed,
            boolean authoritativeReceipt,
            DirectUploadOperationIntentStore.OperationIntent intent,
            TopologyLease topology
    ) {
        DirectUploadPromotionReceiptStore.PromotionReceipt authoritativeReceiptValue = receipt
                .orElseThrow(() -> new IllegalStateException(
                        "direct-upload promotion receipt is required when trustworthy staging is unavailable"));
        long retryDeadline = newOperationDeadline();
        int retryQuorum = authoritativeReceiptValue.requiredQuorum();
        List<RetryCandidate> candidates = resolveRetryCandidates(
                part, authoritativeReceiptValue, topology);
        RetryVerification verification = verifyRetryCandidates(
                part, aggregateDigest, retryDeadline, candidates, retryQuorum);
        topology.runIfCurrent(() -> {
            validateIndependentReplicaTargets(
                    verification.verifiedReplicas().stream().map(NodePromotion::nodeName).toList(),
                    retryQuorum,
                    "verified receipt retry replicas",
                    topology
            );
            if (verification.verifiedReplicas().size() < retryQuorum) {
                incrementOperationMetric("retry", "quorum_failure");
                throw new IllegalStateException(
                        "direct-upload staging is missing and final replica quorum is unavailable");
            }
            operationIntentStore.verify(intent);
            persistRetryPromotionReceipt(
                    part, authoritativeReceiptValue, verification.verifiedReplicas(), intent);
        });
        NodePromotion source = verification.verifiedReplicas().getFirst();
        operationIntentStore.verify(intent);
        trackDegradedWrite(part, verification.verifiedReplicas());
        operationIntentStore.verify(intent);
        scheduleRepairs(part, source.nodeName(), verification.repairTargetNodes());
        operationIntentStore.verify(intent);
        if (authoritativeReceipt) {
            cleanupStagingAfterAuthoritativeReceipt(part, intent, topology);
        } else if (sourceAbsenceConfirmed) {
            retainStagingTombstone(part.stagingDescriptor(), null, intent);
            incrementOperationMetric("staging_cleanup", "success");
        } else {
            incrementOperationMetric("staging_cleanup", "retained_unknown_source");
            log.info("Direct-upload final quorum confirmed with unknown staging state; keeping lifecycle record: partIndex={}",
                    part.partIndex());
        }
        incrementOperationMetric("retry", "success");
        return new DirectUploadPromotionResult(
                source.head().contentLength(),
                source.head().eTag()
        );
    }

    private void cleanupStagingAfterAuthoritativeReceipt(
            DirectUploadPartDescriptor part,
            DirectUploadOperationIntentStore.OperationIntent intent,
            TopologyLease topology
    ) {
        S3Client sourceClient = null;
        RuntimeException providerFailure = null;
        try {
            sourceClient = topology.getClient(part.sourceNode());
        } catch (RuntimeException e) {
            providerFailure = e;
        }
        if (sourceClient == null && providerFailure == null) {
            providerFailure = new IllegalStateException(
                    "storage client unavailable: " + part.sourceNode());
        }
        cleanupStagingObjectsAndRetain(
                part.stagingDescriptor(), sourceClient, providerFailure, intent);
    }

    private List<RetryCandidate> resolveRetryCandidates(
            DirectUploadPartDescriptor part,
            DirectUploadPromotionReceiptStore.PromotionReceipt receipt,
            TopologyLease topology
    ) {
        LinkedHashSet<String> candidateNames = new LinkedHashSet<>();
        candidateNames.addAll(receipt.successfulNodes());
        candidateNames.addAll(receipt.initialTargetNodes());
        candidateNames.addAll(part.targetNodes());

        List<RetryCandidate> candidates = new ArrayList<>();
        boolean requireIndependentPhysicalIdentity = receipt.requiredQuorum() >= 2;
        Map<String, String> physicalIdentityOwners = new LinkedHashMap<>();
        for (String nodeName : candidateNames) {
            NodeConfig nodeConfig;
            S3Client client;
            try {
                nodeConfig = topology.getNodeConfig(nodeName);
                if (nodeConfig == null) {
                    continue;
                }
                String physicalStorageId = requireIndependentPhysicalIdentity
                        ? requirePhysicalStorageId(nodeConfig, "promotion receipt retry topology")
                        : "";
                client = topology.getClient(nodeName);
                if (client == null) {
                    continue;
                }
                if (requireIndependentPhysicalIdentity) {
                    String existingNode = physicalIdentityOwners.putIfAbsent(physicalStorageId, nodeName);
                    if (existingNode != null) {
                        log.warn("Direct-upload retry nodes {} and {} share physical storage {}; skipping duplicate",
                                existingNode, nodeName, physicalStorageId);
                        continue;
                    }
                }
                candidates.add(new RetryCandidate(nodeName, physicalStorageId, client));
            } catch (RuntimeException e) {
                log.warn("Skipping unresolved direct-upload retry candidate: node={}, partIndex={}",
                        nodeName, part.partIndex(), e);
            }
        }
        return List.copyOf(candidates);
    }

    private RetryVerification verifyRetryCandidates(
            DirectUploadPartDescriptor part,
            DirectUploadDigestAccumulator aggregateDigest,
            long retryDeadline,
            List<RetryCandidate> candidates,
            int requiredQuorum
    ) {
        List<NodePromotion> verifiedReplicas = new ArrayList<>();
        LinkedHashSet<String> repairTargetNodes = new LinkedHashSet<>();
        MessageDigest verifiedAggregate = null;
        for (RetryCandidate candidate : candidates) {
            String nodeName = candidate.nodeName();
            S3Client candidateClient = candidate.client();
            try {
                HeadObjectResponse finalHead = candidateClient.headObject(HeadObjectRequest.builder()
                        .bucket(nodeName)
                        .key(part.finalObjectName())
                        .overrideConfiguration(DirectUploadTransferSupport.requestOverrideConfiguration(
                                retryDeadline,
                                "retry final HEAD",
                                part.partIndex()))
                        .build());
                validateFinalObject(part, finalHead);
                MessageDigest candidateAggregate = crossEndpointStreamer.streamAndVerifyObject(
                        candidateClient,
                        nodeName,
                        part.finalObjectName(),
                        finalHead,
                        part,
                        aggregateDigest,
                        retryDeadline
                );
                verifiedReplicas.add(new NodePromotion(nodeName, finalHead));
                if (verifiedAggregate == null) {
                    verifiedAggregate = candidateAggregate;
                }
                if (verifiedReplicas.size() >= requiredQuorum) {
                    break;
                }
            } catch (RuntimeException e) {
                if (part.targetNodes().contains(nodeName)) {
                    repairTargetNodes.add(nodeName);
                }
                log.warn("Direct-upload retry candidate verification failed: node={}, partIndex={}",
                        nodeName, part.partIndex(), e);
            }
        }

        if (verifiedReplicas.size() < requiredQuorum || verifiedAggregate == null) {
            incrementOperationMetric("retry", "quorum_failure");
            throw new IllegalStateException(
                    "direct-upload staging is missing and final replica quorum is unavailable");
        }

        aggregateDigest.commit(verifiedAggregate);
        Set<String> verifiedNodes = verifiedReplicas.stream()
                .map(NodePromotion::nodeName)
                .collect(java.util.stream.Collectors.toSet());
        for (String currentTarget : part.targetNodes()) {
            if (!verifiedNodes.contains(currentTarget)) {
                repairTargetNodes.add(currentTarget);
            }
        }
        return new RetryVerification(List.copyOf(verifiedReplicas), List.copyOf(repairTargetNodes));
    }

    private void validateFinalObject(
            DirectUploadPartDescriptor part,
            HeadObjectResponse finalHead
    ) {
        if (finalHead.contentLength() == null || finalHead.contentLength() != part.size()) {
            throw new IllegalArgumentException("direct-upload final object size mismatch");
        }
        if (!isSafeProviderEtag(finalHead.eTag())) {
            throw new IllegalArgumentException("direct-upload final object ETag is unsafe");
        }
        Map<String, String> metadata = finalHead.metadata() != null ? finalHead.metadata() : Map.of();
        if (!DirectUploadTransferSupport.normalizeHash(part.cipherHash())
                .equals(DirectUploadTransferSupport.normalizeHash(
                        metadata.get(DirectUploadTransferSupport.METADATA_FILE_HASH)))
                || !DirectUploadTransferSupport.normalizeHash(part.cipherHash())
                        .equals(DirectUploadTransferSupport.normalizeHash(
                                metadata.get(DirectUploadTransferSupport.METADATA_CIPHER_HASH)))
                || !DirectUploadTransferSupport.normalizeHash(part.plainHash())
                        .equals(DirectUploadTransferSupport.normalizeHash(
                                metadata.get(DirectUploadTransferSupport.METADATA_PLAIN_HASH)))
                || !part.checksumAlgorithm().equalsIgnoreCase(
                        DirectUploadTransferSupport.normalizeChecksumAlgorithm(
                                metadata.get(DirectUploadTransferSupport.METADATA_CHECKSUM_ALGORITHM)))
                || !Objects.equals(
                        String.valueOf(part.tenantId()),
                        metadata.get(DirectUploadTransferSupport.METADATA_TENANT_ID))) {
            throw new IllegalArgumentException("direct-upload final object metadata mismatch");
        }
    }

    private boolean isSafeProviderEtag(String eTag) {
        if (eTag == null || eTag.length() < 1 || eTag.length() > MAX_DIRECT_UPLOAD_ETAG_LENGTH) {
            return false;
        }
        for (int index = 0; index < eTag.length(); index++) {
            char value = eTag.charAt(index);
            if (value < 0x21 || value > 0x7E) {
                return false;
            }
        }
        return true;
    }

    private void persistPromotionReceipt(
            DirectUploadPartDescriptor part,
            List<NodePromotion> successes,
            DirectUploadOperationIntentStore.OperationIntent intent
    ) {
        try {
            receiptStore.recordSuccess(
                    part, successes.stream().map(NodePromotion::nodeName).toList(), intent);
            incrementOperationMetric("receipt", "success");
        } catch (RuntimeException e) {
            incrementOperationMetric("receipt", "failure");
            log.warn("Direct-upload receipt persistence failed; retaining staging: partIndex={}",
                    part.partIndex(), e);
            throw e;
        }
    }

    private void persistRetryPromotionReceipt(
            DirectUploadPartDescriptor part,
            DirectUploadPromotionReceiptStore.PromotionReceipt authoritativeReceipt,
            List<NodePromotion> successes,
            DirectUploadOperationIntentStore.OperationIntent intent
    ) {
        try {
            receiptStore.recordRetrySuccess(
                    part,
                    authoritativeReceipt,
                    successes.stream().map(NodePromotion::nodeName).toList(),
                    intent
            );
            incrementOperationMetric("receipt", "success");
        } catch (RuntimeException e) {
            incrementOperationMetric("receipt", "failure");
            log.warn("Direct-upload retry receipt expired, drifted, or lost fence: partIndex={}",
                    part.partIndex(), e);
            throw e;
        }
    }

    private void scheduleRepairs(
            DirectUploadPartDescriptor part,
            String sourceNode,
            List<String> failedNodes
    ) {
        if (storageProperties != null && storageProperties.isDelegatedMode()) {
            return;
        }
        for (String failedNode : new LinkedHashSet<>(failedNodes)) {
            if (sourceNode.equals(failedNode)) {
                continue;
            }
            try {
                consistencyRepairService.scheduleImmediateRepairByNodesAsync(
                        part.finalObjectName(), sourceNode, failedNode
                ).whenComplete((repaired, error) -> {
                    if (error == null && Boolean.TRUE.equals(repaired)) {
                        degradedWriteTracker.markNodeRepaired(
                                part.cipherHash(), part.tenantId(), failedNode);
                        incrementOperationMetric("repair", "success");
                    } else {
                        incrementOperationMetric("repair", "failure");
                        log.warn("Direct-upload final replica repair incomplete: sourceNode={}, targetNode={}, partIndex={}",
                                sourceNode, failedNode, part.partIndex(), error);
                    }
                });
                incrementOperationMetric("repair_schedule", "accepted");
            } catch (RuntimeException e) {
                incrementOperationMetric("repair_schedule", "failure");
                log.error("Failed to schedule direct-upload final replica repair: sourceNode={}, targetNode={}",
                        sourceNode, failedNode, e);
            }
        }
    }

    private void trackDegradedWrite(
            DirectUploadPartDescriptor part,
            List<NodePromotion> successes
    ) {
        if (storageProperties != null && storageProperties.isDelegatedMode()) {
            return;
        }
        StorageProperties.DegradedWriteConfig config = storageProperties.getDegradedWrite();
        Set<String> successfulNodes = successes.stream()
                .map(NodePromotion::nodeName)
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
        boolean replicaDeficit = successes.size() < storageProperties.getEffectiveReplicationFactor()
                || part.targetNodes().size() < storageProperties.getEffectiveReplicationFactor()
                || !successfulNodes.containsAll(part.targetNodes());
        if (replicaDeficit && (config == null || !config.isEnabled() || !config.isTrackForSync())) {
            throw new IllegalStateException("direct-upload degraded replica evidence tracking is unavailable");
        }
        storageProperties.validateDegradedWriteTracking();
        if (config == null || !config.isTrackForSync()) {
            return;
        }
        degradedWriteTracker.recordAuthoritativeDegradedWrite(
                part.cipherHash(),
                successes.stream().map(NodePromotion::nodeName).toList(),
                part.tenantId()
        );
    }

    private void deleteStagingAfterSuccess(
            DirectUploadPartDescriptor part,
            S3Client sourceClient,
            DirectUploadOperationIntentStore.OperationIntent intent
    ) {
        cleanupStagingObjectsAndRetain(part.stagingDescriptor(), sourceClient, null, intent);
    }

    private void cleanupStagingObjectsAndRetain(
            DirectUploadStagingDescriptor descriptor,
            S3Client sourceClient,
            RuntimeException initialProviderFailure,
            DirectUploadOperationIntentStore.OperationIntent intent
    ) {
        RuntimeException providerFailure = initialProviderFailure;
        if (sourceClient != null) {
            long cleanupDeadline = newCleanupDeadline();
            providerFailure = deleteTrackedObjectOrCapture(
                    sourceClient, descriptor, descriptor.objectName(), cleanupDeadline, providerFailure, intent);
            providerFailure = deleteTrackedObjectOrCapture(
                    sourceClient, descriptor, descriptor.sealedObjectName(), cleanupDeadline, providerFailure, intent);
        }
        retainStagingTombstone(descriptor, providerFailure, intent);
        if (providerFailure == null) {
            incrementOperationMetric("staging_cleanup", "success");
            return;
        }
        incrementOperationMetric("staging_cleanup", "deferred");
        log.warn("Direct-upload staging entered tombstone retention; deferred deletion scheduled: node={}, partIndex={}",
                descriptor.nodeName(), descriptor.partIndex(), providerFailure);
    }

    private RuntimeException deleteTrackedObjectOrCapture(
            S3Client sourceClient,
            DirectUploadStagingDescriptor descriptor,
            String objectName,
            long cleanupDeadline,
            RuntimeException previousFailure,
            DirectUploadOperationIntentStore.OperationIntent intent
    ) {
        operationIntentStore.verify(intent);
        try {
            deleteStagingObjectWithRetry(
                    sourceClient, descriptor.nodeName(), objectName, cleanupDeadline, descriptor.partIndex());
        } catch (RuntimeException e) {
            if (previousFailure == null) {
                return e;
            }
            if (previousFailure != e) {
                previousFailure.addSuppressed(e);
            }
        }
        return previousFailure;
    }

    private void retainStagingTombstone(
            DirectUploadStagingDescriptor descriptor,
            RuntimeException providerFailure,
            DirectUploadOperationIntentStore.OperationIntent intent
    ) {
        operationIntentStore.verify(intent);
        try {
            stagingTracker.retainAfterDelete(descriptor);
        } catch (RuntimeException tombstoneFailure) {
            if (providerFailure != null) {
                tombstoneFailure.addSuppressed(providerFailure);
            }
            incrementOperationMetric("staging_cleanup", "tombstone_failure");
            throw new IllegalStateException("failed to persist direct-upload staging tombstone", tombstoneFailure);
        }
        operationIntentStore.retire(
                intent,
                Duration.ofHours(storageProperties.getDirectUpload().getEffectiveStagingRetentionHours())
        );
    }

    private void deleteStagingObjectWithRetry(
            S3Client client,
            String bucket,
            String objectName,
            long deadlineNanos,
            int partIndex
    ) {
        for (int attempt = 1; ; attempt++) {
            try {
                deleteStagingObject(client, bucket, objectName, deadlineNanos, partIndex);
                return;
            } catch (RuntimeException failure) {
                boolean retryable = attempt < CLEANUP_DELETE_ATTEMPTS
                        && isRetryableCleanupFailure(failure)
                        && DirectUploadTransferSupport.remainingNanos(deadlineNanos) > 0;
                if (!retryable) {
                    throw failure;
                }
                sleepQuietly(CLEANUP_DELETE_BACKOFF_MILLIS * attempt);
            }
        }
    }

    private boolean isRetryableCleanupFailure(Throwable failure) {
        if (failure instanceof SdkClientException) {
            return true;
        }
        if (failure instanceof S3Exception s3Failure) {
            int status = s3Failure.statusCode();
            return status >= 500 || status == 429 || status == 408;
        }
        return failure.getCause() != null && isRetryableCleanupFailure(failure.getCause());
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private void deleteStagingObject(
            S3Client client,
            String bucket,
            String objectName,
            long deadlineNanos,
            int partIndex
    ) {
        try {
            client.deleteObject(DeleteObjectRequest.builder()
                    .bucket(bucket)
                    .key(objectName)
                    .overrideConfiguration(DirectUploadTransferSupport.requestOverrideConfiguration(
                            deadlineNanos, "staging DELETE", partIndex))
                    .build());
        } catch (S3Exception e) {
            if (!isMissingObject(e)) {
                throw e;
            }
        }
    }

    private void ensureBucketExists(
            S3Client client,
            String nodeName,
            DirectUploadPromotionAttempt attempt
    ) {
        attempt.ensureActive("target bucket HEAD");
        String topologyBucketKey = attempt.topology().revision() + ":" + nodeName;
        if (Boolean.TRUE.equals(bucketExistenceCache.getIfPresent(topologyBucketKey))) {
            return;
        }
        try {
            client.headBucket(HeadBucketRequest.builder()
                    .bucket(nodeName)
                    .overrideConfiguration(DirectUploadTransferSupport.requestOverrideConfiguration(
                            attempt.deadlineNanos(), "target bucket HEAD", attempt.partIndex()))
                    .build());
            attempt.ensureActive("target bucket HEAD");
        } catch (NoSuchBucketException e) {
            createBucket(client, nodeName, attempt);
        } catch (S3Exception e) {
            if (e.statusCode() == 404) {
                createBucket(client, nodeName, attempt);
            } else {
                throw e;
            }
        }
        bucketExistenceCache.put(topologyBucketKey, true);
    }

    private void createBucket(
            S3Client client,
            String nodeName,
            DirectUploadPromotionAttempt attempt
    ) {
        attempt.ensureAuthorized("target bucket CREATE");
        client.createBucket(CreateBucketRequest.builder()
                .bucket(nodeName)
                .overrideConfiguration(DirectUploadTransferSupport.requestOverrideConfiguration(
                        attempt.deadlineNanos(), "target bucket CREATE", attempt.partIndex()))
                .build());
        attempt.ensureAuthorized("target bucket CREATE");
    }

    private S3Client requireClient(String nodeName, TopologyLease topology) {
        S3Client client = topology.getClient(nodeName);
        if (client == null) {
            throw new IllegalStateException("S3 client is unavailable for node " + nodeName);
        }
        return client;
    }

    private void validateIndependentReplicaTargets(
            List<String> targetNodes,
            int requiredIndependentReplicas,
            String topologyLabel,
            TopologyLease topology
    ) {
        if (targetNodes == null || targetNodes.isEmpty()) {
            return;
        }
        Set<String> uniqueNodeNames = new LinkedHashSet<>();
        Map<String, String> physicalIdentityOwners = new LinkedHashMap<>();
        for (String nodeName : targetNodes) {
            if (nodeName == null || nodeName.isBlank() || !uniqueNodeNames.add(nodeName)) {
                throw new IllegalStateException(
                        "direct-upload topology contains duplicate or invalid target node: "
                                + topologyLabel);
            }
            if (requiredIndependentReplicas < 2) {
                continue;
            }
            NodeConfig config = topology.getNodeConfig(nodeName);
            if (config == null) {
                throw new IllegalStateException(
                        "direct-upload physical target identity is unavailable: " + topologyLabel);
            }
            String physicalStorageId = requirePhysicalStorageId(config, topologyLabel);
            String existingNode = physicalIdentityOwners.putIfAbsent(physicalStorageId, nodeName);
            if (existingNode != null) {
                throw new IllegalStateException(
                        "direct-upload topology contains duplicate physical storage identity: "
                                + topologyLabel);
            }
        }
    }

    private String requirePhysicalStorageId(NodeConfig config, String topologyLabel) {
        String physicalStorageId = config == null || config.getPhysicalStorageId() == null
                ? ""
                : config.getPhysicalStorageId().trim();
        if (!PHYSICAL_STORAGE_ID_PATTERN.matcher(physicalStorageId).matches()) {
            throw new IllegalStateException(
                    "direct-upload physical storage identity is unavailable or invalid: " + topologyLabel);
        }
        return physicalStorageId;
    }

    private boolean isMissingObject(S3Exception exception) {
        String code = exception.awsErrorDetails() != null
                ? exception.awsErrorDetails().errorCode()
                : "";
        return exception.statusCode() == 404 || "NoSuchKey".equalsIgnoreCase(code);
    }

    private long newOperationDeadline() {
        return System.nanoTime() + TimeUnit.SECONDS.toNanos(
                storageProperties.getDirectUpload().getEffectiveTransferTimeoutSeconds());
    }

    private long newCleanupDeadline() {
        int timeoutSeconds = Math.min(
                60,
                storageProperties.getDirectUpload().getEffectiveTransferTimeoutSeconds()
        );
        return System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
    }

    private Throwable unwrapCompletionFailure(Throwable throwable) {
        Throwable current = throwable;
        while ((current instanceof CompletionException || current instanceof ExecutionException)
                && current.getCause() != null) {
            current = current.getCause();
        }
        return current;
    }

    private String normalizeEtag(String value) {
        if (value == null) {
            return "";
        }
        String normalized = value.trim();
        if (normalized.length() >= 2
                && normalized.charAt(0) == '\"'
                && normalized.charAt(normalized.length() - 1) == '\"') {
            return normalized.substring(1, normalized.length() - 1);
        }
        return normalized;
    }

    private void incrementOperationMetric(String operation, String result) {
        DirectUploadTransferSupport.incrementOperationMetric(meterRegistry, operation, result);
    }

    private enum PromotionTaskState {
        QUEUED, RUNNING, CANCELLED, DONE
    }

    private final class NodePromotionTask implements Runnable {
        private final DirectUploadPartDescriptor part;
        private final S3Client sourceClient;
        private final HeadObjectResponse sealedHead;
        private final String targetNode;
        private final DirectUploadPromotionAttempt attempt;
        private final AtomicReference<PromotionTaskState> state =
                new AtomicReference<>(PromotionTaskState.QUEUED);
        private final CompletableFuture<NodePromotion> result = new CompletableFuture<>();
        private final CompletableFuture<Void> terminal = new CompletableFuture<>();

        private NodePromotionTask(
                DirectUploadPartDescriptor part,
                S3Client sourceClient,
                HeadObjectResponse sealedHead,
                String targetNode,
                DirectUploadPromotionAttempt attempt
        ) {
            this.part = part;
            this.sourceClient = sourceClient;
            this.sealedHead = sealedHead;
            this.targetNode = targetNode;
            this.attempt = attempt;
        }

        @Override
        public void run() {
            if (!state.compareAndSet(PromotionTaskState.QUEUED, PromotionTaskState.RUNNING)) {
                return;
            }
            try {
                attempt.ensureActive("promotion task");
                result.complete(promoteToNode(part, sourceClient, sealedHead, targetNode, attempt));
            } catch (Throwable throwable) {
                result.completeExceptionally(throwable);
                if (throwable instanceof Error error) {
                    throw error;
                }
            } finally {
                state.set(PromotionTaskState.DONE);
                terminal.complete(null);
            }
        }

        private void cancelBeforeStart() {
            if (state.compareAndSet(PromotionTaskState.QUEUED, PromotionTaskState.CANCELLED)) {
                result.completeExceptionally(new CancellationException(
                        "direct-upload promotion cancelled before start"));
                terminal.complete(null);
            }
        }

        private CompletableFuture<NodePromotion> result() {
            return result;
        }

        private CompletableFuture<Void> terminal() {
            return terminal;
        }

        private String targetNode() {
            return targetNode;
        }
    }

    private record NodePromotion(String nodeName, HeadObjectResponse head) {
    }

    private record RetryVerification(
            List<NodePromotion> verifiedReplicas,
            List<String> repairTargetNodes
    ) {
    }

    private record RetryCandidate(
            String nodeName,
            String physicalStorageId,
            S3Client client
    ) {
    }
}
