package cn.flying.service.upload;

import cn.flying.api.utils.ResultUtils;
import cn.flying.common.constant.ResultEnum;
import cn.flying.common.exception.GeneralException;
import cn.flying.common.exception.RetryableException;
import cn.flying.common.tenant.TenantContext;
import cn.flying.common.util.CommonUtils;
import cn.flying.common.util.IdUtils;
import cn.flying.common.util.UidEncoder;
import cn.flying.dao.vo.file.DirectUploadPartRequest;
import cn.flying.dao.vo.file.DirectUploadPartUrlVO;
import cn.flying.dao.vo.file.DirectUploadSessionRequest;
import cn.flying.dao.vo.file.DirectUploadSessionVO;
import cn.flying.dao.vo.file.FileUploadState;
import cn.flying.platformapi.request.CreateDirectMultipartUploadRequest;
import cn.flying.platformapi.request.DirectMultipartUploadPartRequest;
import cn.flying.platformapi.response.CreateDirectMultipartUploadResponse;
import cn.flying.platformapi.response.DirectMultipartUploadPartUrl;
import cn.flying.service.assistant.FileUploadRedisStateManager;
import cn.flying.service.manifest.ChunkManifestCanonicalizer;
import cn.flying.service.remote.FileRemoteClient;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * Manages client-side direct-upload session creation, idempotent resumption, and cancellation.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DirectUploadSessionService {

    private final FileUploadRedisStateManager redisStateManager;
    private final FileRemoteClient fileRemoteClient;
    private final UploadSessionSupport support;
    private final UploadCleanupRecoveryService cleanupRecoveryService;

    /**
     * Creates or resumes a direct-upload session whose chunk bytes are uploaded directly to object storage.
     */
    public DirectUploadSessionVO startDirectUpload(Long userId, DirectUploadSessionRequest request) {
        if (request == null) {
            throw new GeneralException(ResultEnum.PARAM_IS_INVALID);
        }

        Long targetFileId = decodeOptionalFileId(request.getFileId());
        validateDirectUploadRequest(userId, request, targetFileId);

        String suid = UidEncoder.encodeUid(String.valueOf(userId));
        String clientId = CommonUtils.isBlank(request.getClientId())
                ? UidEncoder.encodeCid(suid)
                : request.getClientId();
        RLock finalizationLock = support.acquireUploadFinalizationLock(clientId);
        try {
            FileUploadState existingState = redisStateManager.getState(clientId);
            if (existingState != null) {
                support.validateUploadOwnership(userId, existingState, clientId);
                support.rejectUnsupportedRecoverySchema(existingState);
                if (!existingState.isDirectUpload()) {
                    throw new GeneralException(ResultEnum.PARAM_ERROR, "客户端ID已被普通上传会话占用");
                }
                support.rejectManualDirectUploadResume(existingState);
                validateDirectUploadResumeRequest(existingState, request, targetFileId);
                redisStateManager.updateLastActivityTime(clientId);
                return toDirectUploadSessionVO(existingState, true);
            }

            Long tenantId = TenantContext.getTenantId();
            support.checkQuotaForNewUploadSession(tenantId, userId, request.getFileSize(), targetFileId);

            CreateDirectMultipartUploadResponse storageResponse = ResultUtils.getData(
                    fileRemoteClient.createDirectMultipartUpload(toStorageCreateRequest(clientId, request))
            );
            List<FileUploadState.DirectUploadPartState> directUploadParts =
                    validateAndBuildDirectUploadPartStates(clientId, tenantId, request, storageResponse);

            FileUploadState state = new FileUploadState(
                    userId,
                    request.getFileName(),
                    request.getFileSize(),
                    request.getContentType(),
                    clientId,
                    request.getChunkSize(),
                    request.getTotalChunks(),
                    targetFileId
            );
            state.setTenantId(tenantId);
            state.setSuid(suid);
            state.setRecoverySchemaVersion(UploadSessionSupport.CURRENT_RECOVERY_SCHEMA_VERSION);
            state.setEncryptionRecoveryVersion(1);
            state.setDirectUpload(true);
            state.setDirectUploadParts(directUploadParts);
            state.setDirectFinalizationStage(UploadSessionSupport.DIRECT_STAGE_SESSION_CREATED);

            redisStateManager.saveNewState(state, suid);
            redisStateManager.updateState(state);
            return toDirectUploadSessionVO(state, false);
        } finally {
            support.releaseUploadFinalizationLock(finalizationLock, clientId);
        }
    }

    /**
     * Aborts a direct-upload session and cleans up staging objects best-effort when safe.
     */
    public boolean abortDirectUpload(Long userId, String clientId) {
        FileUploadState expectedState = redisStateManager.getState(clientId);
        if (expectedState == null) {
            return false;
        }
        support.validateUploadOwnership(userId, expectedState, clientId);
        if (!expectedState.isDirectUpload()) {
            throw new GeneralException(ResultEnum.PARAM_ERROR, "该会话不是直传上传会话");
        }

        RLock finalizationLock = support.acquireUploadFinalizationLock(clientId);
        try {
            FileUploadState latestState = redisStateManager.getState(clientId);
            if (latestState == null) {
                return false;
            }
            support.validateUploadOwnership(userId, latestState, clientId);
            support.rejectUnsupportedRecoverySchema(latestState);
            if (!latestState.isDirectUpload()) {
                throw new GeneralException(ResultEnum.PARAM_ERROR, "该会话不是直传上传会话");
            }
            if (!support.hasSameUploadPlan(expectedState, latestState, clientId)) {
                throw new GeneralException(ResultEnum.FILE_UPLOAD_ERROR, "上传会话状态在取消期间发生变化");
            }
            if (support.isUploadSessionCompleted(latestState)) {
                support.convergeCompletedSessionState(latestState);
                return false;
            }
            if (support.hasDirectFinalizationCheckpoint(latestState)) {
                throw new RetryableException(
                        ResultEnum.SERVICE_UNAVAILABLE,
                        Map.of("reason", "direct upload finalization must be resumed before abort"));
            }
            if (cleanupRecoveryService.reconcileStableTargetBeforeCleanup(latestState)
                    != UploadSessionSupport.CleanupDatabaseDecision.ALLOW_DELETE) {
                return false;
            }
            support.abortDirectUploadStorage(clientId, latestState);
            redisStateManager.removeSession(clientId, latestState.getSuid());
            return true;
        } finally {
            support.releaseUploadFinalizationLock(finalizationLock, clientId);
        }
    }

    private Long decodeOptionalFileId(String fileId) {
        if (CommonUtils.isEmpty(fileId)) {
            return null;
        }
        Long targetFileId = IdUtils.fromExternalId(fileId);
        if (targetFileId == null) {
            throw new GeneralException(ResultEnum.PARAM_ERROR, "fileId 无效");
        }
        return targetFileId;
    }

    private void validateDirectUploadRequest(Long userId, DirectUploadSessionRequest request, Long targetFileId) {
        if (!support.isValidFileName(request.getFileName())) {
            throw new GeneralException("文件名包含非法字符");
        }
        if (request.getFileSize() == null
                || request.getFileSize() <= 0
                || request.getFileSize() > UploadSessionSupport.MAX_FILE_SIZE_BYTES) {
            throw new GeneralException(ResultEnum.FILE_MAX_SIZE_OVERFLOW);
        }
        if (request.getChunkSize() == null
                || request.getChunkSize() <= 0
                || request.getChunkSize() > UploadSessionSupport.MAX_CHUNK_SIZE_BYTES) {
            throw new GeneralException(ResultEnum.PARAM_ERROR, "分片大小超出允许范围");
        }
        if (request.getTotalChunks() == null) {
            throw new GeneralException(ResultEnum.PARAM_ERROR, "分片总数不能为空");
        }
        support.validateUploadPlan(request.getFileSize(), request.getChunkSize(), request.getTotalChunks());
        FileUploadPolicyRegistry.validate(request.getFileName(), request.getContentType());
        request.setContentType(FileUploadPolicyRegistry.normalizeForPersistence(request.getContentType()));
        if (CommonUtils.isEmpty(request.getParts()) || request.getParts().size() != request.getTotalChunks()) {
            throw new GeneralException(ResultEnum.PARAM_ERROR, "直传分片元数据数量与上传计划不匹配");
        }
        validateDirectUploadParts(request);
        support.validateUploadTargetFile(userId, request.getFileName(), request.getFileSize(), targetFileId);
    }

    private void validateDirectUploadParts(DirectUploadSessionRequest request) {
        boolean[] seen = new boolean[request.getTotalChunks()];
        long sizeSum = 0L;
        for (DirectUploadPartRequest part : request.getParts()) {
            if (part == null || part.getIndex() == null
                    || part.getIndex() < 0 || part.getIndex() >= request.getTotalChunks()) {
                throw new GeneralException(ResultEnum.PARAM_ERROR, "直传分片索引无效");
            }
            if (part.getSize() == null) {
                throw new GeneralException(ResultEnum.PARAM_ERROR, "直传分片大小不能为空");
            }
            if (seen[part.getIndex()]) {
                throw new GeneralException(ResultEnum.PARAM_ERROR, "直传分片索引重复");
            }
            seen[part.getIndex()] = true;
            long expectedSize = support.expectedDirectChunkSize(
                    request.getFileSize(), request.getChunkSize(), part.getIndex(), request.getTotalChunks());
            if (part.getSize() != expectedSize) {
                throw new GeneralException(ResultEnum.PARAM_ERROR, "直传分片大小与上传计划不匹配");
            }
            if (CommonUtils.isEmpty(part.getPlainHash()) || CommonUtils.isEmpty(part.getCipherHash())) {
                throw new GeneralException(ResultEnum.PARAM_ERROR, "直传分片哈希不能为空");
            }
            if (part.getPlainHash().length() > 71 || part.getCipherHash().length() > 71) {
                throw new GeneralException(ResultEnum.PARAM_ERROR, "直传分片哈希长度超出限制");
            }
            String plainHash = support.normalizeDirectUploadHash(part.getPlainHash());
            String cipherHash = support.normalizeDirectUploadHash(part.getCipherHash());
            if (!UploadSessionSupport.DIRECT_SHA256_PATTERN.matcher(plainHash).matches()
                    || !UploadSessionSupport.DIRECT_SHA256_PATTERN.matcher(cipherHash).matches()) {
                throw new GeneralException(ResultEnum.PARAM_ERROR, "直传分片哈希必须是规范 SHA-256 摘要");
            }
            String checksumAlgorithm = part.getChecksumAlgorithm();
            if (checksumAlgorithm != null && !checksumAlgorithm.isBlank()
                    && (checksumAlgorithm.length() > 16
                    || !UploadSessionSupport.HASH_ALGORITHM.equalsIgnoreCase(checksumAlgorithm.trim()))) {
                throw new GeneralException(ResultEnum.PARAM_ERROR, "直传分片校验算法仅支持 SHA-256");
            }
            if (!plainHash.equals(cipherHash)) {
                throw new GeneralException(ResultEnum.PARAM_ERROR, "未加密直传分片的明文哈希与密文哈希必须一致");
            }
            sizeSum = Math.addExact(sizeSum, part.getSize());
        }
        if (sizeSum != request.getFileSize()) {
            throw new GeneralException(ResultEnum.PARAM_ERROR, "直传分片总大小与文件大小不匹配");
        }
    }

    private void validateDirectUploadResumeRequest(
            FileUploadState state,
            DirectUploadSessionRequest request,
            Long targetFileId
    ) {
        if (!Objects.equals(state.getFileName(), request.getFileName())
                || state.getFileSize() != request.getFileSize()
                || !Objects.equals(state.getContentType(), request.getContentType())
                || state.getChunkSize() != request.getChunkSize()
                || state.getTotalChunks() != request.getTotalChunks()
                || !Objects.equals(state.getTargetFileId(), targetFileId)
                || state.getDirectUploadParts() == null
                || state.getDirectUploadParts().size() != request.getTotalChunks()) {
            throw directUploadResumeMismatch();
        }

        Map<Integer, DirectUploadPartRequest> declaredParts = new HashMap<>();
        for (DirectUploadPartRequest part : request.getParts()) {
            declaredParts.put(part.getIndex(), part);
        }
        for (FileUploadState.DirectUploadPartState persistedPart : state.getDirectUploadParts()) {
            DirectUploadPartRequest declaredPart = declaredParts.get(persistedPart.getIndex());
            if (declaredPart == null
                    || persistedPart.getSize() != declaredPart.getSize()
                    || !Objects.equals(
                    support.normalizeDirectUploadHash(persistedPart.getPlainHash()),
                    support.normalizeDirectUploadHash(declaredPart.getPlainHash()))
                    || !Objects.equals(
                    support.normalizeDirectUploadHash(persistedPart.getCipherHash()),
                    support.normalizeDirectUploadHash(declaredPart.getCipherHash()))
                    || !Objects.equals(
                    support.normalizeChecksumAlgorithm(persistedPart.getChecksumAlgorithm()),
                    support.normalizeChecksumAlgorithm(declaredPart.getChecksumAlgorithm()))) {
                throw directUploadResumeMismatch();
            }
        }
    }

    private GeneralException directUploadResumeMismatch() {
        return new GeneralException(ResultEnum.PARAM_ERROR, "客户端ID与直传上传会话不匹配");
    }

    private CreateDirectMultipartUploadRequest toStorageCreateRequest(
            String clientId,
            DirectUploadSessionRequest request
    ) {
        List<DirectMultipartUploadPartRequest> parts = request.getParts().stream()
                .sorted(Comparator.comparingInt(DirectUploadPartRequest::getIndex))
                .map(part -> new DirectMultipartUploadPartRequest(
                        part.getIndex(),
                        support.normalizeDirectUploadHash(part.getCipherHash()),
                        part.getSize(),
                        request.getContentType(),
                        support.normalizeDirectUploadHash(part.getPlainHash()),
                        support.normalizeDirectUploadHash(part.getCipherHash()),
                        support.normalizeChecksumAlgorithm(part.getChecksumAlgorithm())
                ))
                .toList();
        return new CreateDirectMultipartUploadRequest(
                clientId,
                request.getFileName(),
                request.getFileSize(),
                request.getChunkSize(),
                request.getContentType(),
                parts
        );
    }

    private List<FileUploadState.DirectUploadPartState> validateAndBuildDirectUploadPartStates(
            String clientId,
            Long tenantId,
            DirectUploadSessionRequest request,
            CreateDirectMultipartUploadResponse response
    ) {
        if (response == null
                || tenantId == null
                || !Objects.equals(clientId, response.sessionId())
                || response.parts() == null
                || response.parts().size() != request.getTotalChunks()
                || response.parts().size() > UploadSessionSupport.MAX_TOTAL_CHUNKS) {
            throw invalidDirectStorageCreateResponse();
        }

        Map<Integer, DirectUploadPartRequest> declaredParts = new HashMap<>();
        for (DirectUploadPartRequest part : request.getParts()) {
            declaredParts.put(part.getIndex(), part);
        }

        long nowEpochSeconds = Instant.now().getEpochSecond();
        Set<Integer> returnedIndexes = new HashSet<>();
        Set<String> returnedStagingObjects = new HashSet<>();
        Set<String> returnedUploadUrls = new HashSet<>();
        List<FileUploadState.DirectUploadPartState> states = new ArrayList<>(response.parts().size());
        for (DirectMultipartUploadPartUrl storagePart : response.parts()) {
            if (storagePart == null
                    || storagePart.partIndex() < 0
                    || storagePart.partIndex() >= request.getTotalChunks()
                    || !returnedIndexes.add(storagePart.partIndex())) {
                throw invalidDirectStorageCreateResponse();
            }
            DirectUploadPartRequest declaredPart = declaredParts.get(storagePart.partIndex());
            String cipherHash = declaredPart == null
                    ? ""
                    : support.normalizeDirectUploadHash(declaredPart.getCipherHash());
            String expectedStoragePath = "storage/tenant/" + tenantId + "/chunk/" + cipherHash;
            String expectedStagingObject = "tenant/" + tenantId + "/staging/direct-upload/"
                    + clientId + "/part-" + storagePart.partIndex();
            String expectedFinalObject = "tenant/" + tenantId + "/" + cipherHash;
            if (declaredPart == null
                    || storagePart.size() != declaredPart.getSize()
                    || !Objects.equals(expectedStoragePath, storagePart.storagePath())
                    || !Objects.equals(expectedStagingObject, storagePart.stagingObjectName())
                    || !Objects.equals(expectedFinalObject, storagePart.finalObjectName())
                    || !isSafeDirectStorageNode(storagePart.nodeName())
                    || !isSafeDirectUploadUrl(storagePart.uploadUrl())
                    || storagePart.expiresAtEpochSeconds() <= nowEpochSeconds
                    || storagePart.expiresAtEpochSeconds() > nowEpochSeconds + TimeUnit.DAYS.toSeconds(7)
                    || !returnedStagingObjects.add(storagePart.stagingObjectName())
                    || !returnedUploadUrls.add(storagePart.uploadUrl())) {
                throw invalidDirectStorageCreateResponse();
            }
            states.add(new FileUploadState.DirectUploadPartState(
                    storagePart.partIndex(),
                    storagePart.size(),
                    support.normalizeDirectUploadHash(declaredPart.getPlainHash()),
                    cipherHash,
                    support.normalizeChecksumAlgorithm(declaredPart.getChecksumAlgorithm()),
                    storagePart.uploadUrl(),
                    storagePart.expiresAtEpochSeconds(),
                    storagePart.storagePath(),
                    storagePart.stagingObjectName(),
                    storagePart.finalObjectName(),
                    storagePart.nodeName()
            ));
        }
        states.sort(Comparator.comparingInt(FileUploadState.DirectUploadPartState::getIndex));
        for (int index = 0; index < states.size(); index++) {
            if (states.get(index).getIndex() != index) {
                throw invalidDirectStorageCreateResponse();
            }
        }
        return states;
    }

    private boolean isSafeDirectUploadUrl(String uploadUrl) {
        if (CommonUtils.isEmpty(uploadUrl) || uploadUrl.length() > 4096) {
            return false;
        }
        try {
            URI uri = URI.create(uploadUrl);
            return uri.isAbsolute()
                    && ("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))
                    && CommonUtils.isNotEmpty(uri.getHost())
                    && uri.getUserInfo() == null
                    && uri.getFragment() == null;
        } catch (IllegalArgumentException exception) {
            return false;
        }
    }

    private boolean isSafeDirectStorageNode(String nodeName) {
        return nodeName != null && UploadSessionSupport.DIRECT_STORAGE_NODE_PATTERN.matcher(nodeName).matches();
    }

    private GeneralException invalidDirectStorageCreateResponse() {
        return new GeneralException(ResultEnum.FILE_SERVICE_ERROR, "对象存储直传创建响应与上传计划不一致");
    }

    private DirectUploadSessionVO toDirectUploadSessionVO(FileUploadState state, boolean resumed) {
        List<DirectUploadPartUrlVO> parts = state.getDirectUploadParts().stream()
                .sorted(Comparator.comparingInt(FileUploadState.DirectUploadPartState::getIndex))
                .map(part -> new DirectUploadPartUrlVO(
                        part.getIndex(),
                        part.getSize(),
                        part.getUploadUrl(),
                        part.getExpiresAtEpochSeconds(),
                        part.getStoragePath(),
                        part.getPlainHash(),
                        part.getCipherHash()
                ))
                .toList();
        return new DirectUploadSessionVO(
                state.getClientId(),
                state.getChunkSize(),
                state.getTotalChunks(),
                resumed,
                ChunkManifestCanonicalizer.SCHEMA_ID,
                parts
        );
    }
}
