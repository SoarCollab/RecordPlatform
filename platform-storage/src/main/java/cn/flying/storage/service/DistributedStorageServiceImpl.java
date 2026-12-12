package cn.flying.storage.service;

import cn.flying.platformapi.constant.Result;
import cn.flying.platformapi.constant.ResultEnum;
import cn.flying.platformapi.external.DistributedStorageService;
import cn.flying.platformapi.request.AbortDirectMultipartUploadRequest;
import cn.flying.platformapi.request.CompleteDirectMultipartUploadRequest;
import cn.flying.platformapi.request.CreateDirectMultipartUploadRequest;
import cn.flying.platformapi.response.CompleteDirectMultipartUploadResponse;
import cn.flying.platformapi.response.CreateDirectMultipartUploadResponse;
import cn.flying.platformapi.response.StorageCapacityVO;
import cn.flying.platformapi.response.StorageObjectHeadVO;
import cn.flying.storage.config.StorageProperties;
import cn.flying.storage.core.FaultDomainManager;
import cn.flying.storage.core.S3ClientManager;
import cn.flying.storage.core.S3Monitor;
import cn.flying.storage.tenant.TenantContextUtil;
import jakarta.annotation.Resource;
import org.apache.dubbo.config.annotation.DubboService;
import org.slf4j.Logger;
import org.springframework.util.CollectionUtils;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Dubbo facade for S3-compatible distributed storage, delegating reads, direct uploads, and cluster admin
 * to focused collaborators while retaining the bounded legacy chunk-write compatibility path.
 */
@DubboService(version = DistributedStorageService.VERSION)
public class DistributedStorageServiceImpl implements DistributedStorageService {

    private static final Logger log = org.slf4j.LoggerFactory.getLogger(DistributedStorageServiceImpl.class);

    private static final int FILE_OPERATION_TIMEOUT_SECONDS = 300;
    private static final String METADATA_FILE_HASH = "file-hash";
    private static final String METADATA_TENANT_ID = "tenant-id";
    private static final Semaphore REPAIR_CHECK_SEMAPHORE = new Semaphore(10);

    @Resource
    private S3ClientManager clientManager;

    @Resource
    private S3Monitor s3Monitor;

    @Resource
    private StorageProperties storageProperties;

    @Resource
    private ConsistencyRepairService consistencyRepairService;

    @Resource
    private FaultDomainManager faultDomainManager;

    @Resource
    private RebalanceService rebalanceService;

    @Resource
    private DegradedWriteTracker degradedWriteTracker;

    @Resource
    private DirectUploadPromotionService directUploadPromotionService;

    @Resource
    private DirectUploadStagingTracker directUploadStagingTracker;

    @Resource
    private StorageReadRouter storageReadRouter;

    @Resource
    private DirectUploadOrchestrator directUploadOrchestrator;

    @Resource
    private StorageClusterAdminService storageClusterAdminService;

    @Resource(name = "storageUploadExecutor")
    private ExecutorService uploadExecutor;

    private final StorageBucketSupport bucketSupport = new StorageBucketSupport();

    @Override
    public Result<List<byte[]>> getFileListByHash(List<String> filePathList, List<String> fileHashList) {
        return readRouter().getFileListByHash(filePathList, fileHashList);
    }

    @Override
    public Result<List<String>> getFileUrlListByHash(List<String> filePathList, List<String> fileHashList) {
        return readRouter().getFileUrlListByHash(filePathList, fileHashList);
    }

    @Override
    public Result<StorageObjectHeadVO> headObject(String filePath, String fileHash) {
        return readRouter().headObject(filePath, fileHash);
    }

    @Override
    public Result<Long> getDegradedWriteCount() {
        return clusterAdminService().getDegradedWriteCount();
    }

    @Override
    public Result<CreateDirectMultipartUploadResponse> createDirectMultipartUpload(
            CreateDirectMultipartUploadRequest request) {
        return orchestrator().createDirectMultipartUpload(request);
    }

    @Override
    public Result<CompleteDirectMultipartUploadResponse> completeDirectMultipartUpload(
            CompleteDirectMultipartUploadRequest request) {
        return orchestrator().completeDirectMultipartUpload(request);
    }

    @Override
    public Result<Boolean> abortDirectMultipartUpload(AbortDirectMultipartUploadRequest request) {
        return orchestrator().abortDirectMultipartUpload(request);
    }

    @Override
    public Result<String> storeFileChunk(byte[] fileData, String fileHash) {
        if (fileData == null || fileData.length == 0 || fileHash == null || fileHash.isEmpty()) {
            log.warn("Invalid storeFileChunk args: fileData={}, fileHash={}",
                    fileData == null ? "null" : fileData.length, fileHash);
            return Result.error(ResultEnum.PARAM_IS_INVALID, null);
        }

        boolean delegatedMode = storageProperties != null && storageProperties.isDelegatedMode();
        List<String> targetNodes = new ArrayList<>(faultDomainManager.getTargetNodes(fileHash));
        if (delegatedMode && targetNodes.size() > 1) {
            targetNodes = List.of(targetNodes.getFirst());
        }
        int requiredReplicas = storageProperties.getEffectiveReplicationFactor();
        int quorumSize = storageProperties.getEffectiveQuorum();
        var degradedWriteConfig = storageProperties.getDegradedWrite();

        if (targetNodes.size() < requiredReplicas) {
            if (!delegatedMode
                    && degradedWriteConfig != null && degradedWriteConfig.isEnabled()
                    && targetNodes.size() >= degradedWriteConfig.getMinReplicas()) {
                log.warn("Degraded write mode: hash={}, requiredReplicas={}, available={}",
                        fileHash, requiredReplicas, targetNodes.size());
                quorumSize = targetNodes.size();
            } else {
                log.error("Insufficient healthy replica nodes: available={}, required={}, minDegraded={}",
                        targetNodes, requiredReplicas,
                        degradedWriteConfig != null ? degradedWriteConfig.getMinReplicas() : "disabled");
                return Result.error(ResultEnum.STORAGE_INSUFFICIENT_REPLICAS, null);
            }
        }

        try {
            Long tenantId = TenantContextUtil.getTenantIdOrDefault();
            String tenantObjectPath = TenantContextUtil.buildTenantObjectPath(tenantId, fileHash);

            List<CompletableFuture<String>> uploadFutures = new ArrayList<>();
            for (String node : targetNodes) {
                uploadFutures.add(uploadToNodeAsyncWithResult(node, tenantObjectPath, fileData, fileHash, tenantId));
            }

            QuorumResult quorumResult = storeWithQuorum(uploadFutures, targetNodes, quorumSize, fileHash);
            if (!quorumResult.isSuccess()) {
                uploadFutures.forEach(f -> cancelIfNotDone(f, "upload"));
                log.error("Chunk write quorum failed: hash={}, success={}, required={}",
                        fileHash, quorumResult.getSuccessCount(), quorumSize);
                return Result.error(ResultEnum.STORAGE_QUORUM_NOT_REACHED, null);
            }

            String logicalPath = TenantContextUtil.buildChunkPath(fileHash);
            log.info("Stored chunk '{}' to {} node(s) (quorum={}/{}, path={})",
                    fileHash, quorumResult.getSuccessCount(), quorumResult.getSuccessCount(),
                    targetNodes.size(), logicalPath);

            if (!delegatedMode) {
                boolean trackForSync = degradedWriteConfig != null && degradedWriteConfig.isTrackForSync();
                if (trackForSync) {
                    degradedWriteTracker.recordAuthoritativeDegradedWrite(
                            fileHash, quorumResult.getSuccessNodes(), tenantId);
                }
                scheduleRepairIfNeededForDomains(
                        uploadFutures, targetNodes, tenantObjectPath, fileHash, tenantId, trackForSync);
            }

            return Result.success(logicalPath);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.error("Chunk write interrupted: hash={}", fileHash, e);
            return Result.error(ResultEnum.FILE_SERVICE_ERROR, null);
        } catch (Exception e) {
            log.error("Chunk write '{}' failed: {}", fileHash, e.getMessage(), e);
            return Result.error(ResultEnum.FILE_SERVICE_ERROR, null);
        }
    }

    @Override
    public Result<Boolean> deleteFile(Map<String, String> fileContent) {
        if (CollectionUtils.isEmpty(fileContent)) {
            log.warn("deleteFile called with empty fileContent");
            return Result.success(true);
        }

        List<String> errors = new ArrayList<>();
        for (Map.Entry<String, String> entry : fileContent.entrySet()) {
            String fileHash = entry.getKey();
            String filePath = entry.getValue();

            try {
                TenantContextUtil.ParsedChunkPath parsedPath = TenantContextUtil.parseChunkPath(filePath);
                if (parsedPath == null) {
                    errors.add("invalid chunk path format");
                    continue;
                }

                if (!fileHash.equals(parsedPath.objectName())) {
                    errors.add("hash mismatch with path");
                    continue;
                }

                List<String> targetNodes = getDeleteCandidateNodes(fileHash, parsedPath);
                if (targetNodes.isEmpty()) {
                    errors.add("no candidate nodes found");
                    continue;
                }

                String objectPath = parsedPath.objectPath();
                for (String nodeName : targetNodes) {
                    try {
                        deleteFromNode(nodeName, objectPath);
                    } catch (Exception e) {
                        log.warn("Object delete failed on node {}, errorClass={}",
                                nodeName, e.getClass().getSimpleName());
                    }
                }
                log.info("Deleted one file chunk from {} candidate nodes", targetNodes.size());
            } catch (Exception e) {
                log.error("Failed to delete one file chunk, errorClass={}", e.getClass().getSimpleName());
                errors.add(e.getClass().getSimpleName());
            }
        }

        if (!errors.isEmpty()) {
            log.warn("Some file chunks failed to delete: failureCount={}", errors.size());
            return Result.error(ResultEnum.FILE_SERVICE_ERROR, false);
        }
        return Result.success(true);
    }

    @Override
    public Result<Map<String, Boolean>> getClusterHealth() {
        return clusterAdminService().getClusterHealth();
    }

    @Override
    public Result<StorageCapacityVO> getStorageCapacity() {
        return clusterAdminService().getStorageCapacity();
    }

    @Override
    public Result<Map<String, Map<String, Object>>> getDomainHealth() {
        return clusterAdminService().getDomainHealth();
    }

    @Override
    public Result<List<String>> getChunkLocations(String chunkHash) {
        return clusterAdminService().getChunkLocations(chunkHash);
    }

    @Override
    public Result<String> triggerRebalance(String targetDomain) {
        return clusterAdminService().triggerRebalance(targetDomain);
    }

    @Override
    public Result<Map<String, Object>> getRebalanceStatus() {
        return clusterAdminService().getRebalanceStatus();
    }

    private StorageReadRouter readRouter() {
        if (storageReadRouter == null) {
            storageReadRouter = new StorageReadRouter(clientManager, s3Monitor, faultDomainManager);
        }
        return storageReadRouter;
    }

    private DirectUploadOrchestrator orchestrator() {
        if (directUploadOrchestrator == null) {
            directUploadOrchestrator = new DirectUploadOrchestrator(
                    clientManager,
                    s3Monitor,
                    storageProperties,
                    faultDomainManager,
                    directUploadPromotionService,
                    directUploadStagingTracker
            );
        }
        return directUploadOrchestrator;
    }

    private StorageClusterAdminService clusterAdminService() {
        if (storageClusterAdminService == null) {
            storageClusterAdminService = new StorageClusterAdminService(
                    clientManager,
                    s3Monitor,
                    storageProperties,
                    faultDomainManager,
                    rebalanceService,
                    degradedWriteTracker
            );
        }
        return storageClusterAdminService;
    }

    private static class QuorumResult {
        private final boolean success;
        private final int successCount;
        private final List<String> successNodes;
        private final List<String> failedNodes;

        QuorumResult(boolean success, int successCount, List<String> successNodes, List<String> failedNodes) {
            this.success = success;
            this.successCount = successCount;
            this.successNodes = successNodes;
            this.failedNodes = failedNodes;
        }

        boolean isSuccess() { return success; }
        int getSuccessCount() { return successCount; }
        List<String> getSuccessNodes() { return successNodes; }
        List<String> getFailedNodes() { return failedNodes; }
    }

    private QuorumResult storeWithQuorum(
            List<CompletableFuture<String>> futures,
            List<String> nodes,
            int quorumSize,
            String fileHash
    ) throws InterruptedException {
        CompletableFuture<QuorumResult> resultFuture = new CompletableFuture<>();
        AtomicInteger successCount = new AtomicInteger(0);
        AtomicInteger failureCount = new AtomicInteger(0);
        List<String> successNodes = new CopyOnWriteArrayList<>();
        List<String> failedNodes = new CopyOnWriteArrayList<>();

        for (int i = 0; i < futures.size(); i++) {
            final String nodeName = nodes.get(i);
            futures.get(i).whenComplete((result, error) -> {
                if (error == null && result != null) {
                    successNodes.add(nodeName);
                    int currentSuccess = successCount.incrementAndGet();
                    if (currentSuccess >= quorumSize && !resultFuture.isDone()) {
                        resultFuture.complete(new QuorumResult(true, currentSuccess,
                                new ArrayList<>(successNodes), new ArrayList<>(failedNodes)));
                    }
                } else {
                    failedNodes.add(nodeName);
                    int currentFailure = failureCount.incrementAndGet();
                    if (currentFailure > futures.size() - quorumSize && !resultFuture.isDone()) {
                        resultFuture.complete(new QuorumResult(false, successCount.get(),
                                new ArrayList<>(successNodes), new ArrayList<>(failedNodes)));
                    }
                }
                if (successCount.get() + failureCount.get() >= futures.size() && !resultFuture.isDone()) {
                    boolean success = successCount.get() >= quorumSize;
                    resultFuture.complete(new QuorumResult(success, successCount.get(),
                            new ArrayList<>(successNodes), new ArrayList<>(failedNodes)));
                }
            });
        }

        try {
            QuorumResult result = resultFuture.get(FILE_OPERATION_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (result.isSuccess()) {
                cancelPendingFutures(futures, "upload-after-quorum");
                return new QuorumResult(
                        true,
                        successCount.get(),
                        new ArrayList<>(successNodes),
                        new ArrayList<>(failedNodes)
                );
            }
            return result;
        } catch (TimeoutException e) {
            log.error("Chunk write quorum timed out (>{}s): hash={}", FILE_OPERATION_TIMEOUT_SECONDS, fileHash);
            cancelPendingFutures(futures, "upload-timeout");
            return new QuorumResult(false, successCount.get(),
                    new ArrayList<>(successNodes), new ArrayList<>(failedNodes));
        } catch (ExecutionException e) {
            log.error("Chunk write quorum exception: hash={}", fileHash, e);
            cancelPendingFutures(futures, "upload-exception");
            return new QuorumResult(false, successCount.get(),
                    new ArrayList<>(successNodes), new ArrayList<>(failedNodes));
        }
    }

    private void scheduleRepairIfNeededForDomains(
            List<CompletableFuture<String>> futures,
            List<String> nodes,
            String objectPath,
            String objectHash,
            Long tenantId,
            boolean trackForSync
    ) {
        CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).whenComplete((v, ex) -> {
            if (!REPAIR_CHECK_SEMAPHORE.tryAcquire()) {
                log.warn("Immediate repair queue saturated, skipping check: object={}", objectPath);
                return;
            }
            try {
                List<String> successNodes = new ArrayList<>();
                List<String> failedNodes = new ArrayList<>();
                for (int i = 0; i < futures.size(); i++) {
                    if (futures.get(i).isCompletedExceptionally()) {
                        failedNodes.add(nodes.get(i));
                    } else {
                        successNodes.add(nodes.get(i));
                    }
                }
                if (!failedNodes.isEmpty() && !successNodes.isEmpty()) {
                    String sourceNode = successNodes.getFirst();
                    for (String failedNode : failedNodes) {
                        CompletableFuture<Boolean> repairFuture;
                        try {
                            repairFuture = consistencyRepairService.scheduleImmediateRepairByNodesAsync(
                                    objectPath, sourceNode, failedNode);
                        } catch (RuntimeException repairScheduleError) {
                            log.warn("Failed to schedule immediate repair: object={}, source={}, target={}",
                                    objectPath, sourceNode, failedNode, repairScheduleError);
                            continue;
                        }
                        if (repairFuture == null) {
                            continue;
                        }
                        repairFuture.whenComplete((repaired, repairError) -> {
                            if (repairError != null || !Boolean.TRUE.equals(repaired) || !trackForSync) {
                                return;
                            }
                            try {
                                degradedWriteTracker.markNodeRepaired(objectHash, tenantId, failedNode);
                            } catch (RuntimeException trackingError) {
                                log.warn("Repair succeeded but failed to update degraded record: object={}, target={}",
                                        objectPath, failedNode, trackingError);
                            }
                        });
                    }
                }
            } finally {
                REPAIR_CHECK_SEMAPHORE.release();
            }
        });
    }

    private void cancelIfNotDone(CompletableFuture<?> future, String name) {
        if (!future.isDone()) {
            boolean cancelled = future.cancel(true);
            log.debug("Cancelled pending future {}: cancelled={}", name, cancelled);
        }
    }

    private void cancelPendingFutures(List<? extends CompletableFuture<?>> futures, String name) {
        for (CompletableFuture<?> future : futures) {
            cancelIfNotDone(future, name);
        }
    }

    private CompletableFuture<String> uploadToNodeAsyncWithResult(
            String nodeName,
            String objectName,
            byte[] file,
            String fileHash,
            Long tenantId
    ) {
        return CompletableFuture.supplyAsync(() -> {
            if (!s3Monitor.isNodeOnline(nodeName)) {
                throw new RuntimeException("Node '" + nodeName + "' is offline, cannot upload file '" + objectName + "'.");
            }
            S3Client client = clientManager.getClient(nodeName);
            if (client == null) {
                throw new RuntimeException("Cannot get S3Client for online node: " + nodeName);
            }
            try {
                bucketSupport.ensureBucketExists(client, nodeName, nodeName, null);
                PutObjectRequest request = PutObjectRequest.builder()
                        .bucket(nodeName)
                        .key(objectName)
                        .contentLength((long) file.length)
                        .metadata(buildObjectMetadata(fileHash, tenantId))
                        .build();
                client.putObject(request, RequestBody.fromBytes(file));
                return nodeName;
            } catch (Exception e) {
                log.error("Upload of '{}' to node '{}' failed: {}", objectName, nodeName, e.getMessage());
                throw new RuntimeException("Upload of '" + objectName + "' to node '" + nodeName + "' failed: " + e.getMessage(), e);
            }
        }, uploadExecutor);
    }

    private Map<String, String> buildObjectMetadata(String fileHash, Long tenantId) {
        Map<String, String> metadata = new HashMap<>();
        metadata.put(METADATA_FILE_HASH, fileHash);
        metadata.put(METADATA_TENANT_ID, String.valueOf(tenantId));
        return metadata;
    }

    private List<String> getDeleteCandidateNodes(String fileHash, TenantContextUtil.ParsedChunkPath parsedPath) {
        LinkedHashSet<String> nodes = new LinkedHashSet<>();
        StorageReadRouter.addLegacyNodeFirst(nodes, parsedPath);
        nodes.addAll(faultDomainManager.getCandidateNodes(fileHash));
        List<String> activeDomains = faultDomainManager.getActiveDomains();
        if (!CollectionUtils.isEmpty(activeDomains)) {
            for (String domainName : activeDomains) {
                nodes.addAll(faultDomainManager.getNodesInDomain(domainName));
            }
        }
        return new ArrayList<>(nodes);
    }

    private void deleteFromNode(String nodeName, String objectName) {
        if (!s3Monitor.isNodeOnline(nodeName)) {
            log.warn("Node '{}' is offline, skipping delete for '{}'", nodeName, objectName);
            return;
        }
        S3Client client = clientManager.getClient(nodeName);
        if (client == null) {
            log.warn("Cannot get S3Client for node {}", nodeName);
            return;
        }
        client.deleteObject(DeleteObjectRequest.builder()
                .bucket(nodeName)
                .key(objectName)
                .build());
    }
}
