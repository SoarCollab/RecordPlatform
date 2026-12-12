package cn.flying.storage.service;

import cn.flying.platformapi.constant.Result;
import cn.flying.platformapi.constant.ResultEnum;
import cn.flying.platformapi.request.AbortDirectMultipartUploadRequest;
import cn.flying.platformapi.request.CompleteDirectMultipartUploadRequest;
import cn.flying.platformapi.request.CreateDirectMultipartUploadRequest;
import cn.flying.platformapi.request.DirectMultipartCompletedPart;
import cn.flying.platformapi.request.DirectMultipartUploadPartRequest;
import cn.flying.platformapi.response.CompleteDirectMultipartUploadResponse;
import cn.flying.platformapi.response.CreateDirectMultipartUploadResponse;
import cn.flying.platformapi.response.DirectMultipartCompletedPartVO;
import cn.flying.platformapi.response.DirectMultipartUploadPartUrl;
import cn.flying.storage.config.StorageProperties;
import cn.flying.storage.core.FaultDomainManager;
import cn.flying.storage.core.S3ClientManager;
import cn.flying.storage.core.S3Monitor;
import cn.flying.storage.tenant.TenantContextUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.CollectionUtils;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.services.s3.presigner.model.PresignedPutObjectRequest;
import software.amazon.awssdk.services.s3.presigner.model.PutObjectPresignRequest;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

/**
 * Orchestrates direct-multipart presigned URL issuance, completion promotion, and staging abort cleanup.
 */
@Component
public class DirectUploadOrchestrator {

    private static final Logger log = LoggerFactory.getLogger(DirectUploadOrchestrator.class);
    private static final int EXPIRY_HOURS = 24;
    private static final int MAX_DIRECT_UPLOAD_PARTS = 10_000;
    private static final int MAX_DIRECT_UPLOAD_ETAG_LENGTH = 255;
    private static final String CHECKSUM_ALGORITHM_SHA256 = "SHA-256";
    private static final String HASH_PREFIX_SHA256 = "sha256:";
    private static final String STAGING_PREFIX = "staging/direct-upload";

    private final S3ClientManager clientManager;
    private final S3Monitor s3Monitor;
    private final StorageProperties storageProperties;
    private final FaultDomainManager faultDomainManager;
    private final DirectUploadPromotionService directUploadPromotionService;
    private final DirectUploadStagingTracker directUploadStagingTracker;
    private final StorageBucketSupport bucketSupport = new StorageBucketSupport();

    /** Creates the direct-upload orchestrator. */
    public DirectUploadOrchestrator(
            S3ClientManager clientManager,
            S3Monitor s3Monitor,
            StorageProperties storageProperties,
            FaultDomainManager faultDomainManager,
            DirectUploadPromotionService directUploadPromotionService,
            DirectUploadStagingTracker directUploadStagingTracker
    ) {
        this.clientManager = clientManager;
        this.s3Monitor = s3Monitor;
        this.storageProperties = storageProperties;
        this.faultDomainManager = faultDomainManager;
        this.directUploadPromotionService = directUploadPromotionService;
        this.directUploadStagingTracker = directUploadStagingTracker;
    }

    /** Validates the direct-upload session plan and issues presigned PUT URLs for staging parts. */
    public Result<CreateDirectMultipartUploadResponse> createDirectMultipartUpload(
            CreateDirectMultipartUploadRequest request) {
        if (!isValidDirectUploadCreateRequest(request)) {
            return Result.error(ResultEnum.PARAM_IS_INVALID, null);
        }

        Long tenantId = requireDirectUploadTenantId();
        if (tenantId == null) {
            return Result.error(ResultEnum.PARAM_IS_INVALID, null);
        }
        List<DirectMultipartUploadPartUrl> urls = new ArrayList<>(request.parts().size());
        List<DirectMultipartUploadPartRequest> orderedParts = request.parts().stream()
                .sorted(Comparator.comparingInt(DirectMultipartUploadPartRequest::partIndex))
                .toList();
        for (DirectMultipartUploadPartRequest part : orderedParts) {
            try {
                urls.add(createPresignedPartUrl(request, part, tenantId));
            } catch (Exception e) {
                log.error("Failed to create presigned direct-upload part URL: sessionId={}, partIndex={}",
                        request.sessionId(), part != null ? part.partIndex() : null, e);
                return Result.error(ResultEnum.FILE_SERVICE_ERROR, null);
            }
        }
        return Result.success(new CreateDirectMultipartUploadResponse(request.sessionId(), urls));
    }

    /** Validates completed parts, promotes them to final replicas, and computes whole-file contentHash. */
    public Result<CompleteDirectMultipartUploadResponse> completeDirectMultipartUpload(
            CompleteDirectMultipartUploadRequest request) {
        if (request == null || !isValidDirectUploadSessionId(request.sessionId())
                || CollectionUtils.isEmpty(request.parts())
                || request.parts().size() > MAX_DIRECT_UPLOAD_PARTS) {
            return Result.error(ResultEnum.PARAM_IS_INVALID, null);
        }

        if (request.parts().stream().anyMatch(Objects::isNull)) {
            return Result.error(ResultEnum.PARAM_IS_INVALID, null);
        }
        List<DirectMultipartCompletedPart> orderedParts = request.parts().stream()
                .sorted(Comparator.comparingInt(DirectMultipartCompletedPart::partIndex))
                .toList();
        if (!hasContiguousDirectUploadParts(orderedParts)
                || !hasValidDirectUploadTotalSize(orderedParts)) {
            return Result.error(ResultEnum.PARAM_IS_INVALID, null);
        }

        Long tenantId = requireDirectUploadTenantId();
        if (tenantId == null) {
            return Result.error(ResultEnum.PARAM_IS_INVALID, null);
        }
        List<TrustedDirectUploadPart> trustedParts = new ArrayList<>(orderedParts.size());
        for (DirectMultipartCompletedPart part : orderedParts) {
            try {
                trustedParts.add(toTrustedDirectUploadPart(request.sessionId(), part, tenantId));
            } catch (IllegalArgumentException e) {
                log.warn("Invalid direct-upload part completion metadata: sessionId={}, partIndex={}, reason={}",
                        request.sessionId(), part != null ? part.partIndex() : null, e.getMessage());
                return Result.error(ResultEnum.PARAM_IS_INVALID, null);
            } catch (IllegalStateException e) {
                log.warn("Insufficient direct-upload target replicas: sessionId={}, partIndex={}, reason={}",
                        request.sessionId(), part != null ? part.partIndex() : null, e.getMessage());
                return Result.error(ResultEnum.STORAGE_INSUFFICIENT_REPLICAS, null);
            }
        }

        List<DirectMultipartCompletedPartVO> completedParts = new ArrayList<>(trustedParts.size());
        DirectUploadDigestAccumulator contentDigest = DirectUploadDigestAccumulator.sha256();
        for (TrustedDirectUploadPart trustedPart : trustedParts) {
            try {
                DirectUploadPromotionResult promotedPart = directUploadPromotionService.promote(
                        trustedPart.toPromotionDescriptor(),
                        contentDigest
                );
                completedParts.add(toDirectMultipartCompletedPartVO(trustedPart, promotedPart));
            } catch (Exception e) {
                log.error("Direct-upload part verification/promotion failed: sessionId={}, partIndex={}",
                        request.sessionId(), trustedPart.partIndex(), e);
                return Result.error(ResultEnum.FILE_SERVICE_ERROR, null);
            }
        }

        String contentHash = contentDigest.finishHash();
        return Result.success(new CompleteDirectMultipartUploadResponse(
                request.sessionId(),
                contentHash,
                completedParts));
    }

    /** Aborts a direct-upload session and cleans up staged objects idempotently. */
    public Result<Boolean> abortDirectMultipartUpload(AbortDirectMultipartUploadRequest request) {
        if (request == null || CollectionUtils.isEmpty(request.parts())) {
            return Result.success(true);
        }
        if (!isValidDirectUploadSessionId(request.sessionId())
                || request.parts().size() > MAX_DIRECT_UPLOAD_PARTS) {
            return Result.error(ResultEnum.PARAM_IS_INVALID, false);
        }

        Long tenantId = requireDirectUploadTenantId();
        if (tenantId == null) {
            return Result.error(ResultEnum.PARAM_IS_INVALID, false);
        }
        List<DirectUploadStagingDescriptor> stagingDescriptors = new ArrayList<>(request.parts().size());
        for (DirectMultipartCompletedPart part : request.parts()) {
            try {
                stagingDescriptors.add(toTrustedDirectUploadStagingDescriptor(
                        request.sessionId(), part, tenantId));
            } catch (IllegalArgumentException e) {
                log.warn("Invalid direct-upload abort metadata: sessionId={}, partIndex={}, reason={}",
                        request.sessionId(), part != null ? part.partIndex() : null, e.getMessage());
                return Result.error(ResultEnum.PARAM_IS_INVALID, false);
            }
        }

        boolean allCleaned = true;
        for (DirectUploadStagingDescriptor stagingDescriptor : stagingDescriptors) {
            try {
                directUploadPromotionService.abort(stagingDescriptor);
            } catch (Exception e) {
                allCleaned = false;
                log.warn("Failed to abort direct-upload staging part: sessionId={}, partIndex={}, node={}",
                        request.sessionId(), stagingDescriptor.partIndex(), stagingDescriptor.nodeName(), e);
            }
        }
        if (!allCleaned) {
            return Result.error(ResultEnum.FILE_SERVICE_ERROR, false);
        }
        return Result.success(true);
    }

    private boolean hasContiguousDirectUploadParts(List<DirectMultipartCompletedPart> parts) {
        for (int index = 0; index < parts.size(); index++) {
            DirectMultipartCompletedPart part = parts.get(index);
            if (part == null || part.partIndex() != index) {
                return false;
            }
        }
        return true;
    }

    private boolean hasValidDirectUploadTotalSize(List<DirectMultipartCompletedPart> parts) {
        long totalSize = 0;
        try {
            for (DirectMultipartCompletedPart part : parts) {
                totalSize = Math.addExact(totalSize, part.size());
            }
        } catch (ArithmeticException e) {
            return false;
        }
        return totalSize > 0
                && totalSize <= storageProperties.getDirectUpload().getEffectiveMaxFileSizeBytes();
    }

    private Long requireDirectUploadTenantId() {
        try {
            return TenantContextUtil.requireTenantId();
        } catch (IllegalStateException e) {
            log.warn("Rejected direct-upload request without valid tenant context: {}", e.getMessage());
            return null;
        }
    }

    private DirectMultipartUploadPartUrl createPresignedPartUrl(
            CreateDirectMultipartUploadRequest request,
            DirectMultipartUploadPartRequest part,
            Long tenantId
    ) {
        String nodeName = selectWritableNode(part.objectName());
        try (S3ClientManager.TopologyLease topology = clientManager.acquireTopologyLease()) {
            S3Client client = topology.getClient(nodeName);
            S3Presigner presigner = topology.getPresigner(nodeName);
            if (client == null || presigner == null) {
                throw new IllegalStateException("S3 client or presigner is unavailable for node " + nodeName);
            }

            bucketSupport.ensureBucketExists(client, nodeName, nodeName, topology.revision());

            String directObjectName = normalizeHash(part.cipherHash());
            String stagingObjectName = buildDirectUploadStagingObjectName(
                    tenantId, request.sessionId(), part.partIndex());
            String finalObjectName = buildDirectUploadFinalObjectName(tenantId, directObjectName);
            PutObjectRequest putObjectRequest = PutObjectRequest.builder()
                    .bucket(nodeName)
                    .key(stagingObjectName)
                    .contentLength(part.size())
                    .build();
            PutObjectPresignRequest presignRequest = PutObjectPresignRequest.builder()
                    .signatureDuration(Duration.ofHours(EXPIRY_HOURS))
                    .putObjectRequest(putObjectRequest)
                    .build();
            PresignedPutObjectRequest presignedRequest = presigner.presignPutObject(presignRequest);

            directUploadStagingTracker.record(new DirectUploadStagingDescriptor(
                    tenantId,
                    request.sessionId(),
                    part.partIndex(),
                    nodeName,
                    stagingObjectName
            ));
            topology.verifyCurrent();

            long expiresAt = System.currentTimeMillis() / 1000L
                    + TimeUnit.HOURS.toSeconds(EXPIRY_HOURS);
            return new DirectMultipartUploadPartUrl(
                    part.partIndex(),
                    presignedRequest.url().toString(),
                    expiresAt,
                    buildDirectUploadStoragePath(tenantId, directObjectName),
                    stagingObjectName,
                    finalObjectName,
                    nodeName,
                    part.size()
            );
        }
    }

    private List<String> resolveDirectUploadTargetNodes(String cipherHash) {
        storageProperties.validateDegradedWriteTracking();
        List<String> targetNodes = new ArrayList<>(new LinkedHashSet<>(
                faultDomainManager.getTargetNodes(cipherHash)));
        int requiredReplicas = storageProperties.getEffectiveReplicationFactor();
        StorageProperties.DegradedWriteConfig degradedWriteConfig = storageProperties.getDegradedWrite();
        if (targetNodes.size() < requiredReplicas) {
            if (!storageProperties.isDelegatedMode()
                    && degradedWriteConfig != null && degradedWriteConfig.isEnabled()
                    && targetNodes.size() >= degradedWriteConfig.getMinReplicas()) {
                log.warn("Direct-upload degraded write mode: hash={}, requiredReplicas={}, available={}",
                        cipherHash, requiredReplicas, targetNodes.size());
            } else {
                throw new IllegalStateException("direct-upload target replicas are insufficient");
            }
        }
        if (targetNodes.isEmpty()) {
            throw new IllegalStateException("No online storage node available for " + cipherHash);
        }
        if (storageProperties.isDelegatedMode() && targetNodes.size() > 1) {
            return List.of(targetNodes.getFirst());
        }
        return targetNodes;
    }

    private int resolveDirectUploadQuorum(List<String> targetNodes) {
        if (storageProperties.isDelegatedMode()) {
            return 1;
        }
        int requiredReplicas = storageProperties.getEffectiveReplicationFactor();
        if (targetNodes.size() < requiredReplicas) {
            return targetNodes.size();
        }
        return storageProperties.getEffectiveQuorum();
    }

    private String selectWritableNode(String objectName) {
        List<String> targetNodes = faultDomainManager.getTargetNodes(objectName);
        for (String node : targetNodes) {
            if (s3Monitor.isNodeOnline(node)) {
                return node;
            }
        }
        throw new IllegalStateException("No online storage node available for " + objectName);
    }

    private String buildDirectUploadStagingObjectName(Long tenantId, String sessionId, int partIndex) {
        return "tenant/" + tenantId + "/" + STAGING_PREFIX + "/" + sessionId + "/part-" + partIndex;
    }

    private String buildDirectUploadFinalObjectName(Long tenantId, String cipherHash) {
        return TenantContextUtil.buildTenantObjectPath(tenantId, normalizeHash(cipherHash));
    }

    private String buildDirectUploadStoragePath(Long tenantId, String cipherHash) {
        return "storage/tenant/" + tenantId + "/chunk/" + normalizeHash(cipherHash);
    }

    private boolean isValidDirectUploadCreateRequest(CreateDirectMultipartUploadRequest request) {
        if (request == null
                || !isValidDirectUploadSessionId(request.sessionId())
                || request.fileName() == null
                || request.fileName().isBlank()
                || request.fileName().length() > 255
                || request.contentType() == null
                || request.contentType().isBlank()
                || request.contentType().length() > 255
                || CollectionUtils.isEmpty(request.parts())) {
            return false;
        }

        StorageProperties.DirectUploadConfig config = storageProperties.getDirectUpload();
        if (request.totalSize() <= 0
                || request.totalSize() > config.getEffectiveMaxFileSizeBytes()
                || request.chunkSize() <= 0
                || request.chunkSize() > config.getEffectiveMaxPartSizeBytes()) {
            return false;
        }
        long expectedPartCount = (request.totalSize() + request.chunkSize() - 1L)
                / request.chunkSize();
        if (expectedPartCount <= 0
                || expectedPartCount > MAX_DIRECT_UPLOAD_PARTS
                || request.parts().size() != expectedPartCount
                || request.parts().stream().anyMatch(Objects::isNull)) {
            return false;
        }

        List<DirectMultipartUploadPartRequest> orderedParts = request.parts().stream()
                .sorted(Comparator.comparingInt(DirectMultipartUploadPartRequest::partIndex))
                .toList();
        long sizeSum = 0;
        for (int index = 0; index < orderedParts.size(); index++) {
            DirectMultipartUploadPartRequest part = orderedParts.get(index);
            long expectedSize = Math.min(
                    (long) request.chunkSize(),
                    request.totalSize() - (long) index * request.chunkSize()
            );
            if (part.partIndex() != index
                    || part.size() != expectedSize
                    || !isValidDirectUploadPart(part)) {
                return false;
            }
            try {
                sizeSum = Math.addExact(sizeSum, part.size());
            } catch (ArithmeticException e) {
                return false;
            }
        }
        return sizeSum == request.totalSize();
    }

    private boolean isValidDirectUploadPart(DirectMultipartUploadPartRequest part) {
        return part != null
                && part.partIndex() >= 0
                && part.size() > 0
                && part.size() <= storageProperties.getDirectUpload().getEffectiveMaxPartSizeBytes()
                && part.objectName() != null
                && !part.objectName().isBlank()
                && isSha256Hash(part.objectName())
                && isSha256Hash(part.plainHash())
                && isSha256Hash(part.cipherHash())
                && CHECKSUM_ALGORITHM_SHA256.equals(part.checksumAlgorithm())
                && normalizeHash(part.objectName()).equals(normalizeHash(part.cipherHash()))
                && normalizeHash(part.plainHash()).equals(normalizeHash(part.cipherHash()));
    }

    private boolean isValidCompletedDirectPart(
            DirectMultipartCompletedPart part,
            boolean requireEtag
    ) {
        return part != null
                && part.partIndex() >= 0
                && part.size() > 0
                && isValidDirectUploadNodeName(part.nodeName())
                && part.stagingObjectName() != null
                && !part.stagingObjectName().isBlank()
                && part.finalObjectName() != null
                && !part.finalObjectName().isBlank()
                && part.storagePath() != null
                && !part.storagePath().isBlank()
                && isSha256Hash(part.plainHash())
                && isSha256Hash(part.cipherHash())
                && CHECKSUM_ALGORITHM_SHA256.equals(part.checksumAlgorithm())
                && normalizeHash(part.plainHash()).equals(normalizeHash(part.cipherHash()))
                && part.size() <= storageProperties.getDirectUpload().getEffectiveMaxPartSizeBytes()
                && (!requireEtag || isSafeDirectUploadEtag(part.eTag()));
    }

    private boolean isSafeDirectUploadEtag(String eTag) {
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

    private TrustedDirectUploadPart toTrustedDirectUploadPart(
            String sessionId,
            DirectMultipartCompletedPart part,
            Long tenantId
    ) {
        if (!isValidDirectUploadSessionId(sessionId)
                || !isValidCompletedDirectPart(part, true)) {
            throw new IllegalArgumentException("invalid direct-upload part metadata");
        }
        String cipherHash = normalizeHash(part.cipherHash());
        String expectedStagingObjectName = buildDirectUploadStagingObjectName(
                tenantId, sessionId, part.partIndex());
        String expectedFinalObjectName = buildDirectUploadFinalObjectName(tenantId, cipherHash);
        String expectedStoragePath = buildDirectUploadStoragePath(tenantId, cipherHash);
        if (!expectedStagingObjectName.equals(part.stagingObjectName())
                || !expectedFinalObjectName.equals(part.finalObjectName())
                || !expectedStoragePath.equals(part.storagePath())) {
            throw new IllegalArgumentException("direct-upload object paths do not match the session");
        }

        List<String> targetNodes = resolveDirectUploadTargetNodes(cipherHash);
        return new TrustedDirectUploadPart(
                part,
                tenantId,
                sessionId,
                expectedStagingObjectName,
                expectedFinalObjectName,
                expectedStoragePath,
                targetNodes,
                resolveDirectUploadQuorum(targetNodes)
        );
    }

    private DirectUploadStagingDescriptor toTrustedDirectUploadStagingDescriptor(
            String sessionId,
            DirectMultipartCompletedPart part,
            Long tenantId
    ) {
        if (!isValidDirectUploadSessionId(sessionId)
                || !isValidCompletedDirectPart(part, false)) {
            throw new IllegalArgumentException("invalid direct-upload staging metadata");
        }
        String cipherHash = normalizeHash(part.cipherHash());
        String expectedStagingObjectName = buildDirectUploadStagingObjectName(
                tenantId, sessionId, part.partIndex());
        String expectedFinalObjectName = buildDirectUploadFinalObjectName(tenantId, cipherHash);
        String expectedStoragePath = buildDirectUploadStoragePath(tenantId, cipherHash);
        if (!expectedStagingObjectName.equals(part.stagingObjectName())
                || !expectedFinalObjectName.equals(part.finalObjectName())
                || !expectedStoragePath.equals(part.storagePath())) {
            throw new IllegalArgumentException("direct-upload object paths do not match the session");
        }
        return new DirectUploadStagingDescriptor(
                tenantId,
                sessionId,
                part.partIndex(),
                part.nodeName(),
                expectedStagingObjectName
        );
    }

    private DirectMultipartCompletedPartVO toDirectMultipartCompletedPartVO(
            TrustedDirectUploadPart part,
            DirectUploadPromotionResult result
    ) {
        return new DirectMultipartCompletedPartVO(
                part.partIndex(),
                part.storagePath(),
                result.size(),
                result.eTag(),
                part.plainHash(),
                part.cipherHash(),
                part.checksumAlgorithm()
        );
    }

    private boolean isValidDirectUploadSessionId(String sessionId) {
        if (sessionId == null || sessionId.isBlank() || sessionId.length() > 64) {
            return false;
        }
        for (int index = 0; index < sessionId.length(); index++) {
            char value = sessionId.charAt(index);
            if (!((value >= 'A' && value <= 'Z')
                    || (value >= 'a' && value <= 'z')
                    || (value >= '0' && value <= '9')
                    || value == '-')) {
                return false;
            }
        }
        return true;
    }

    private boolean isValidDirectUploadNodeName(String nodeName) {
        if (nodeName == null || nodeName.isBlank() || nodeName.length() > 128) {
            return false;
        }
        for (int index = 0; index < nodeName.length(); index++) {
            char value = nodeName.charAt(index);
            if (!((value >= 'A' && value <= 'Z')
                    || (value >= 'a' && value <= 'z')
                    || (value >= '0' && value <= '9')
                    || value == '-'
                    || value == '_'
                    || value == '.')) {
                return false;
            }
        }
        return true;
    }

    private boolean isSha256Hash(String value) {
        String normalized = normalizeHash(value);
        if (!normalized.equals(value) || !normalized.startsWith(HASH_PREFIX_SHA256)) {
            return false;
        }
        String hex = normalized.substring(HASH_PREFIX_SHA256.length());
        if (hex.length() != 64) {
            return false;
        }
        for (int i = 0; i < hex.length(); i++) {
            char c = hex.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) {
                return false;
            }
        }
        return true;
    }

    private String normalizeHash(String value) {
        return value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
    }

    private record TrustedDirectUploadPart(
            DirectMultipartCompletedPart source,
            Long tenantId,
            String sessionId,
            String stagingObjectName,
            String finalObjectName,
            String storagePath,
            List<String> targetNodes,
            int requiredQuorum
    ) {
        private TrustedDirectUploadPart {
            targetNodes = List.copyOf(targetNodes);
        }

        private int partIndex() {
            return source.partIndex();
        }

        private String nodeName() {
            return source.nodeName();
        }

        private long size() {
            return source.size();
        }

        private String eTag() {
            return source.eTag();
        }

        private String plainHash() {
            return source.plainHash();
        }

        private String cipherHash() {
            return source.cipherHash();
        }

        private String checksumAlgorithm() {
            return source.checksumAlgorithm();
        }

        private DirectUploadPartDescriptor toPromotionDescriptor() {
            return new DirectUploadPartDescriptor(
                    tenantId,
                    sessionId,
                    partIndex(),
                    nodeName(),
                    stagingObjectName,
                    finalObjectName,
                    size(),
                    eTag(),
                    plainHash(),
                    cipherHash(),
                    checksumAlgorithm(),
                    targetNodes,
                    requiredQuorum
            );
        }
    }
}
