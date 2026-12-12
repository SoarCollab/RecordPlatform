package cn.flying.service.upload;

import cn.flying.api.utils.ResultUtils;
import cn.flying.common.constant.FileUploadStatus;
import cn.flying.common.constant.ResultEnum;
import cn.flying.common.exception.GeneralException;
import cn.flying.common.exception.RetryableException;
import cn.flying.common.util.CommonUtils;
import cn.flying.common.util.IdUtils;
import cn.flying.common.util.JsonConverter;
import cn.flying.dao.vo.file.DirectUploadCompletePartRequest;
import cn.flying.dao.vo.file.DirectUploadCompleteRequest;
import cn.flying.dao.vo.file.DirectUploadCompleteVO;
import cn.flying.dao.vo.file.FileUploadState;
import cn.flying.platformapi.request.CompleteDirectMultipartUploadRequest;
import cn.flying.platformapi.request.DirectMultipartCompletedPart;
import cn.flying.platformapi.request.StoreFileResponse;
import cn.flying.platformapi.response.CompleteDirectMultipartUploadResponse;
import cn.flying.platformapi.response.DirectMultipartCompletedPartVO;
import cn.flying.service.FileService;
import cn.flying.service.QuotaService;
import cn.flying.service.assistant.FileUploadRedisStateManager;
import cn.flying.service.encryption.FramedAeadCrypto;
import cn.flying.service.manifest.ChunkManifestCanonicalizer;
import cn.flying.service.manifest.ChunkManifestChunk;
import cn.flying.service.manifest.ChunkManifestDraft;
import cn.flying.service.manifest.ChunkManifestService;
import cn.flying.service.manifest.ChunkManifestView;
import cn.flying.service.remote.FileRemoteClient;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Handles direct-upload finalization, quota/PREPARE checkpointing, storage completion binding,
 * chain attestation checkpoints, and canonical manifest registration.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DirectUploadFinalizationService {

    private final FileUploadRedisStateManager redisStateManager;
    private final FileService fileService;
    private final QuotaService quotaService;
    private final FileRemoteClient fileRemoteClient;
    private final ChunkManifestService chunkManifestService;
    private final UploadSessionSupport support;

    /**
     * Completes a direct-upload session by validating storage metadata, registering the file, and saving the manifest.
     */
    public DirectUploadCompleteVO completeDirectUpload(
            Long userId,
            String clientId,
            DirectUploadCompleteRequest request
    ) {
        FileUploadState state = redisStateManager.getState(clientId);
        if (state == null) {
            throw new GeneralException(ResultEnum.UPLOAD_SESSION_NOT_FOUND);
        }
        support.validateUploadOwnership(userId, state, clientId);
        support.rejectUnsupportedRecoverySchema(state);
        if (!state.isDirectUpload()) {
            throw new GeneralException(ResultEnum.PARAM_ERROR, "该会话不是直传上传会话");
        }
        support.rejectManualDirectUploadResume(state);
        support.rejectUnboundPreparedCheckpoint(state);
        if (support.isUploadSessionCompleted(state)) {
            support.convergeCompletedSessionState(state);
            return new DirectUploadCompleteVO(
                    clientId,
                    IdUtils.toExternalId(state.getDirectFileId()),
                    state.getDirectFileHash(),
                    state.getDirectTransactionHash(),
                    state.getDirectManifestHash(),
                    UploadSessionSupport.UPLOAD_SESSION_STATUS_COMPLETED
            );
        }
        RLock finalizationLock = support.acquireUploadFinalizationLock(clientId);
        try {
            return completeDirectUploadWithFinalizationLock(userId, clientId, request, state);
        } finally {
            support.releaseUploadFinalizationLock(finalizationLock, clientId);
        }
    }

    /**
     * Completes direct-upload finalization while the caller already holds the session finalizer lock.
     */
    public DirectUploadCompleteVO completeDirectUploadWithFinalizationLock(
            Long userId,
            String clientId,
            DirectUploadCompleteRequest request,
            FileUploadState expectedState
    ) {
        FileUploadState state = support.requireLatestUploadState(userId, clientId, expectedState);
        if (!state.isDirectUpload()) {
            throw new GeneralException(ResultEnum.PARAM_ERROR, "该会话不是直传上传会话");
        }
        support.rejectManualDirectUploadResume(state);
        if (support.isUploadSessionCompleted(state)) {
            support.convergeCompletedSessionState(state);
            return new DirectUploadCompleteVO(
                    clientId,
                    IdUtils.toExternalId(state.getDirectFileId()),
                    state.getDirectFileHash(),
                    state.getDirectTransactionHash(),
                    state.getDirectManifestHash(),
                    UploadSessionSupport.UPLOAD_SESSION_STATUS_COMPLETED
            );
        }
        if (request == null || CommonUtils.isEmpty(request.getParts())) {
            throw new GeneralException(ResultEnum.PARAM_IS_INVALID, "分片完成元数据不能为空");
        }

        Map<Integer, DirectUploadCompletePartRequest> completedPartMap = indexCompletedParts(request);
        List<DirectMultipartCompletedPart> storageParts = buildStorageCompleteParts(state, completedPartMap);
        CompleteDirectMultipartUploadResponse storageResponse = resolveDirectStorageCompletion(
                userId, clientId, state, completedPartMap, storageParts);
        DirectPreparedFinalizationReservation reservation =
                reserveDirectQuotaPrepareAndAcquireFileLock(userId, state);
        state = reservation.state();
        Long preparedFileId = reservation.preparedFileId();
        RLock preparedFileLock = reservation.preparedFileLock();
        try {
            state = requireLatestPreparedCompletionState(userId, clientId, state, preparedFileId);
            String fileParam = generateDirectUploadFileParam(state);
            cn.flying.dao.dto.File storedFile = resolveDirectStoredFile(
                    userId, state, storageResponse.parts(), fileParam);
            ChunkManifestView manifest = resolveDirectManifest(
                    userId, state, storedFile, storageResponse.parts());

            state.setDirectManifestHash(manifest.manifestHash());
            state.setDirectFinalizationStage(UploadSessionSupport.DIRECT_STAGE_MANIFEST_STORED);
            redisStateManager.updateState(state);
            redisStateManager.markCompleted(clientId, state.getSuid(), 300);

            return new DirectUploadCompleteVO(
                    clientId,
                    IdUtils.toExternalId(storedFile.getId()),
                    storedFile.getFileHash(),
                    storedFile.getTransactionHash(),
                    manifest.manifestHash(),
                    UploadSessionSupport.UPLOAD_SESSION_STATUS_COMPLETED
            );
        } finally {
            support.releasePreparedFileFinalizationLock(preparedFileLock, preparedFileId);
        }
    }

    /**
     * Reserves tenant quota and persists the PREPARE database record under the tenant quota completion lock.
     */
    public FileUploadState reserveQuotaAndPrepareStoreFile(Long userId, FileUploadState state) {
        Long tenantId = support.resolveTenantId(state);
        RLock lock = support.acquireQuotaCompletionLock(tenantId);
        try {
            FileUploadState latestState = support.requireLatestUploadState(
                    userId, state.getClientId(), state);
            if (latestState.isPrepareStored()) {
                if (latestState.getPreparedFileId() == null) {
                    throw new GeneralException(ResultEnum.FILE_RECORD_ERROR,
                            "上传会话缺少稳定 PREPARE 文件ID");
                }
                log.info("上传会话已完成 PREPARE 落库，跳过重复预占位: clientId={}", latestState.getClientId());
                return latestState;
            }

            if (support.shouldCheckQuotaForSession(latestState)) {
                quotaService.checkUploadQuota(tenantId, userId, latestState.getFileSize());
            }
            if (latestState.getPreparedFileId() == null) {
                support.rejectUnsupportedRecoverySchema(latestState);
                Long preparedFileId = latestState.getTargetFileId() != null
                        ? latestState.getTargetFileId()
                        : IdUtils.nextEntityId();
                if (preparedFileId == null || preparedFileId <= 0) {
                    throw new GeneralException(ResultEnum.FILE_RECORD_ERROR,
                            "无法分配稳定 PREPARE 文件ID");
                }
                latestState.setPreparedFileId(preparedFileId);
                if (latestState.isDirectUpload()) {
                    latestState.setDirectFinalizationStage(UploadSessionSupport.DIRECT_STAGE_PREPARE_ID_ALLOCATED);
                }
                redisStateManager.updateState(latestState);
            }
            cn.flying.dao.dto.File preparedFile = fileService.prepareStoreFileWithStableId(
                    userId,
                    latestState.getTargetFileId(),
                    latestState.getPreparedFileId(),
                    latestState.getFileName(),
                    latestState.getFileSize());
            support.validatePreparedFile(latestState, preparedFile, userId);
            if (latestState.isDirectUpload()) {
                latestState.setDirectFinalizationStage(UploadSessionSupport.DIRECT_STAGE_PREPARE_STORED);
            }
            latestState.setPrepareStored(true);
            redisStateManager.updateState(latestState);
            return latestState;
        } finally {
            support.releaseQuotaCompletionLock(lock, tenantId);
        }
    }

    /**
     * Reloads and verifies complete upload/processed/key state prior to final assembly.
     */
    public FileUploadState requireLatestCompletionState(
            Long userId,
            String clientId,
            FileUploadState initialState,
            int expectedChunks
    ) {
        FileUploadState latestState = support.requireLatestUploadState(userId, clientId, initialState);
        if (support.isUploadSessionCompleted(latestState)) {
            return latestState;
        }
        if (redisStateManager.isSessionPaused(clientId)) {
            throw new GeneralException(ResultEnum.FILE_UPLOAD_ERROR, "上传会话已暂停");
        }
        requireCompleteChunkState(latestState, expectedChunks);
        return latestState;
    }

    /**
     * Verifies that uploaded, processed, hash, and key checkpoints cover every chunk index.
     */
    public void requireCompleteChunkState(FileUploadState state, int expectedChunks) {
        Set<Integer> uploadedChunks = state.getUploadedChunks();
        Set<Integer> processedChunks = state.getProcessedChunks();
        Map<String, String> chunkHashes = state.getChunkHashes();
        Map<Integer, byte[]> keys = state.getKeys();
        if (support.isFramedV2(state)) {
            if (uploadedChunks == null
                    || processedChunks == null
                    || chunkHashes == null
                    || uploadedChunks.size() != expectedChunks
                    || processedChunks.size() != expectedChunks
                    || chunkHashes.size() != expectedChunks
                    || state.getFileDataKey() == null
                    || state.getFileDataKey().length != FramedAeadCrypto.FILE_DEK_SIZE
                    || state.getFileNonce() == null
                    || state.getFileNonce().length != FramedAeadCrypto.FILE_NONCE_SIZE
                    || state.getFramePlainSize() == null) {
                throw incompleteCompletionState(state, expectedChunks);
            }
            for (int index = 0; index < expectedChunks; index++) {
                String hash = chunkHashes.get("chunk_" + index);
                if (!uploadedChunks.contains(index)
                        || !processedChunks.contains(index)
                        || hash == null
                        || hash.isBlank()) {
                    throw incompleteCompletionState(state, expectedChunks);
                }
            }
            return;
        }
        if (uploadedChunks == null
                || processedChunks == null
                || chunkHashes == null
                || keys == null
                || uploadedChunks.size() != expectedChunks
                || processedChunks.size() != expectedChunks
                || chunkHashes.size() != expectedChunks
                || keys.size() != expectedChunks) {
            throw incompleteCompletionState(state, expectedChunks);
        }
        for (int index = 0; index < expectedChunks; index++) {
            String hash = chunkHashes.get("chunk_" + index);
            byte[] key = keys.get(index);
            if (!uploadedChunks.contains(index)
                    || !processedChunks.contains(index)
                    || hash == null
                    || hash.isBlank()
                    || key == null
                    || key.length == 0) {
                throw incompleteCompletionState(state, expectedChunks);
            }
        }
    }

    private RetryableException incompleteCompletionState(FileUploadState state, int expectedChunks) {
        int processed = state.getProcessedChunks() == null ? 0 : state.getProcessedChunks().size();
        return new RetryableException(
                ResultEnum.SERVICE_UNAVAILABLE,
                Map.of("processed", processed, "expected", expectedChunks));
    }

    private Map<Integer, DirectUploadCompletePartRequest> indexCompletedParts(DirectUploadCompleteRequest request) {
        if (request.getParts().size() > UploadSessionSupport.MAX_TOTAL_CHUNKS) {
            throw new GeneralException(ResultEnum.PARAM_ERROR,
                    "直传完成分片数量不能超过 " + UploadSessionSupport.MAX_TOTAL_CHUNKS);
        }
        Map<Integer, DirectUploadCompletePartRequest> result = new HashMap<>();
        for (DirectUploadCompletePartRequest part : request.getParts()) {
            if (part == null) {
                throw new GeneralException(ResultEnum.PARAM_ERROR, "直传完成分片不能为空");
            }
            String eTag = part.getETag();
            if (!support.isSafeDirectUploadEtag(eTag)) {
                throw new GeneralException(ResultEnum.PARAM_ERROR,
                        "直传完成分片 ETag 必须是 1 到 255 个可见 ASCII 字符");
            }
            if (part.getIndex() == null || part.getIndex() < 0
                    || result.put(part.getIndex(), part) != null) {
                throw new GeneralException(ResultEnum.PARAM_ERROR, "直传完成分片索引重复或为空");
            }
        }
        return result;
    }

    private List<DirectMultipartCompletedPart> buildStorageCompleteParts(
            FileUploadState state,
            Map<Integer, DirectUploadCompletePartRequest> completedPartMap) {
        if (state.getDirectUploadParts() == null
                || state.getDirectUploadParts().size() > UploadSessionSupport.MAX_TOTAL_CHUNKS
                || state.getDirectUploadParts().size() != state.getTotalChunks()
                || completedPartMap.size() != state.getTotalChunks()) {
            throw new GeneralException(ResultEnum.PARAM_ERROR, "直传完成分片数量与上传计划不匹配");
        }

        List<DirectMultipartCompletedPart> parts = new ArrayList<>(state.getDirectUploadParts().size());
        for (FileUploadState.DirectUploadPartState part : state.getDirectUploadParts()) {
            DirectUploadCompletePartRequest completedPart = completedPartMap.get(part.getIndex());
            if (completedPart == null) {
                throw new GeneralException(ResultEnum.PARAM_ERROR, "直传完成缺少分片: " + part.getIndex());
            }
            parts.add(support.toStorageCompletedPart(part, completedPart.getETag()));
        }
        parts.sort(Comparator.comparingInt(DirectMultipartCompletedPart::partIndex));
        return parts;
    }

    private CompleteDirectMultipartUploadResponse resolveDirectStorageCompletion(
            Long userId,
            String clientId,
            FileUploadState state,
            Map<Integer, DirectUploadCompletePartRequest> completedPartMap,
            List<DirectMultipartCompletedPart> storageParts
    ) {
        CompleteDirectMultipartUploadResponse candidate;
        if (state.getDirectCompletedParts() != null && !state.getDirectCompletedParts().isEmpty()) {
            candidate = restoreDirectStorageCompletion(clientId, state);
        } else {
            support.recheckQuotaBeforeFinalProcessing(userId, state);
            candidate = ResultUtils.getData(fileRemoteClient.completeDirectMultipartUpload(
                    new CompleteDirectMultipartUploadRequest(clientId, storageParts)));
        }

        CompleteDirectMultipartUploadResponse validated = validateDirectStorageCompletion(
                clientId, state, completedPartMap, candidate);
        if (state.getDirectCompletedParts() == null || state.getDirectCompletedParts().isEmpty()) {
            state.setContentHash(validated.contentHash());
            state.setDirectCompletedParts(toDirectCompletedPartStates(validated.parts()));
            state.setDirectFinalizationStage(UploadSessionSupport.DIRECT_STAGE_STORAGE_COMPLETED);
            redisStateManager.updateState(state);
        }
        return validated;
    }

    private CompleteDirectMultipartUploadResponse restoreDirectStorageCompletion(
            String clientId,
            FileUploadState state
    ) {
        List<DirectMultipartCompletedPartVO> parts = state.getDirectCompletedParts().stream()
                .map(part -> new DirectMultipartCompletedPartVO(
                        part.getIndex(),
                        part.getStoragePath(),
                        part.getSize(),
                        part.getETag(),
                        part.getPlainHash(),
                        part.getCipherHash(),
                        part.getChecksumAlgorithm()))
                .toList();
        return new CompleteDirectMultipartUploadResponse(clientId, state.getContentHash(), parts);
    }

    private CompleteDirectMultipartUploadResponse validateDirectStorageCompletion(
            String clientId,
            FileUploadState state,
            Map<Integer, DirectUploadCompletePartRequest> completedPartMap,
            CompleteDirectMultipartUploadResponse response
    ) {
        if (response == null
                || !Objects.equals(clientId, response.sessionId())
                || response.parts() == null
                || response.parts().size() != state.getTotalChunks()
                || response.parts().size() > UploadSessionSupport.MAX_TOTAL_CHUNKS) {
            throw invalidDirectStorageCompletion();
        }

        String contentHash;
        try {
            contentHash = support.requireContentHash(response.contentHash());
        } catch (GeneralException exception) {
            throw invalidDirectStorageCompletion();
        }
        if (CommonUtils.isNotEmpty(state.getContentHash())
                && !Objects.equals(support.requireContentHash(state.getContentHash()), contentHash)) {
            throw invalidDirectStorageCompletion();
        }

        Map<Integer, FileUploadState.DirectUploadPartState> trustedPlan = indexTrustedDirectParts(state);
        Map<Integer, DirectMultipartCompletedPartVO> returnedParts = new HashMap<>();
        long returnedSize = 0L;
        for (DirectMultipartCompletedPartVO returnedPart : response.parts()) {
            if (returnedPart == null
                    || returnedPart.partIndex() < 0
                    || returnedPart.partIndex() >= state.getTotalChunks()
                    || returnedParts.put(returnedPart.partIndex(), returnedPart) != null) {
                throw invalidDirectStorageCompletion();
            }
            FileUploadState.DirectUploadPartState trustedPart = trustedPlan.get(returnedPart.partIndex());
            DirectUploadCompletePartRequest declaredPart = completedPartMap.get(returnedPart.partIndex());
            if (!matchesDirectStoragePart(trustedPart, declaredPart, returnedPart)) {
                throw invalidDirectStorageCompletion();
            }
            try {
                returnedSize = Math.addExact(returnedSize, returnedPart.size());
            } catch (ArithmeticException e) {
                throw invalidDirectStorageCompletion();
            }
        }
        if (returnedSize != state.getFileSize() || returnedParts.size() != trustedPlan.size()) {
            throw invalidDirectStorageCompletion();
        }

        if (state.getTotalChunks() == 1) {
            String singlePartHash = support.normalizeDirectUploadHash(
                    trustedPlan.get(0) == null ? null : trustedPlan.get(0).getPlainHash());
            if (singlePartHash.matches("^sha256:[0-9a-f]{64}$")
                    && !Objects.equals(singlePartHash, contentHash)) {
                throw invalidDirectStorageCompletion();
            }
        }

        List<DirectMultipartCompletedPartVO> orderedParts = returnedParts.values().stream()
                .sorted(Comparator.comparingInt(DirectMultipartCompletedPartVO::partIndex))
                .toList();
        return new CompleteDirectMultipartUploadResponse(clientId, contentHash, orderedParts);
    }

    private Map<Integer, FileUploadState.DirectUploadPartState> indexTrustedDirectParts(FileUploadState state) {
        if (state.getDirectUploadParts() == null
                || state.getDirectUploadParts().size() != state.getTotalChunks()
                || state.getDirectUploadParts().size() > UploadSessionSupport.MAX_TOTAL_CHUNKS) {
            throw invalidDirectStorageCompletion();
        }
        Map<Integer, FileUploadState.DirectUploadPartState> indexed = new HashMap<>();
        for (FileUploadState.DirectUploadPartState part : state.getDirectUploadParts()) {
            if (part == null
                    || part.getIndex() < 0
                    || part.getIndex() >= state.getTotalChunks()
                    || indexed.put(part.getIndex(), part) != null) {
                throw invalidDirectStorageCompletion();
            }
        }
        return indexed;
    }

    private boolean matchesDirectStoragePart(
            FileUploadState.DirectUploadPartState trustedPart,
            DirectUploadCompletePartRequest declaredPart,
            DirectMultipartCompletedPartVO returnedPart
    ) {
        return trustedPart != null
                && declaredPart != null
                && returnedPart.size() == trustedPart.getSize()
                && Objects.equals(returnedPart.storagePath(), trustedPart.getStoragePath())
                && isCanonicalDirectUploadHash(returnedPart.plainHash())
                && isCanonicalDirectUploadHash(trustedPart.getPlainHash())
                && Objects.equals(
                support.normalizeDirectUploadHash(returnedPart.plainHash()),
                support.normalizeDirectUploadHash(trustedPart.getPlainHash()))
                && isCanonicalDirectUploadHash(returnedPart.cipherHash())
                && isCanonicalDirectUploadHash(trustedPart.getCipherHash())
                && Objects.equals(
                support.normalizeDirectUploadHash(returnedPart.cipherHash()),
                support.normalizeDirectUploadHash(trustedPart.getCipherHash()))
                && isSupportedDirectChecksum(returnedPart.checksumAlgorithm())
                && isSupportedDirectChecksum(trustedPart.getChecksumAlgorithm())
                && support.normalizeChecksumAlgorithm(returnedPart.checksumAlgorithm())
                .equalsIgnoreCase(support.normalizeChecksumAlgorithm(trustedPart.getChecksumAlgorithm()))
                && support.isSafeDirectUploadEtag(declaredPart.getETag())
                && support.isSafeDirectUploadEtag(returnedPart.eTag());
    }

    private boolean isCanonicalDirectUploadHash(String value) {
        return value != null
                && value.length() <= 71
                && UploadSessionSupport.DIRECT_SHA256_PATTERN
                .matcher(support.normalizeDirectUploadHash(value)).matches();
    }

    private boolean isSupportedDirectChecksum(String value) {
        return value != null
                && value.length() <= 16
                && UploadSessionSupport.HASH_ALGORITHM.equalsIgnoreCase(value.trim());
    }

    private List<FileUploadState.DirectUploadCompletedPartState> toDirectCompletedPartStates(
            List<DirectMultipartCompletedPartVO> completedParts
    ) {
        return completedParts.stream()
                .map(part -> new FileUploadState.DirectUploadCompletedPartState(
                        part.partIndex(),
                        part.storagePath(),
                        part.size(),
                        part.eTag(),
                        part.plainHash(),
                        part.cipherHash(),
                        support.normalizeChecksumAlgorithm(part.checksumAlgorithm())))
                .toList();
    }

    private GeneralException invalidDirectStorageCompletion() {
        return new GeneralException(ResultEnum.FILE_SERVICE_ERROR, "对象存储直传完成证据与上传计划不一致");
    }

    private DirectPreparedFinalizationReservation reserveDirectQuotaPrepareAndAcquireFileLock(
            Long userId,
            FileUploadState state
    ) {
        Long tenantId = support.resolveTenantId(state);
        RLock quotaLock = support.acquireQuotaCompletionLock(tenantId);
        RLock preparedFileLock = null;
        Long preparedFileId = null;
        try {
            FileUploadState latestState = support.requireLatestUploadState(userId, state.getClientId(), state);
            if (!latestState.isDirectUpload()) {
                throw new GeneralException(ResultEnum.PARAM_ERROR, "该会话不是直传上传会话");
            }
            if (!latestState.isPrepareStored() && support.shouldCheckQuotaForSession(latestState)) {
                quotaService.checkUploadQuota(tenantId, userId, latestState.getFileSize());
            }
            if (latestState.getPreparedFileId() == null) {
                support.rejectUnsupportedRecoverySchema(latestState);
                preparedFileId = latestState.getTargetFileId() != null
                        ? latestState.getTargetFileId()
                        : IdUtils.nextEntityId();
                if (preparedFileId == null || preparedFileId <= 0) {
                    throw new GeneralException(ResultEnum.FILE_RECORD_ERROR,
                            "无法分配稳定 PREPARE 文件ID");
                }
                latestState.setPreparedFileId(preparedFileId);
                latestState.setDirectFinalizationStage(UploadSessionSupport.DIRECT_STAGE_PREPARE_ID_ALLOCATED);
                redisStateManager.updateState(latestState);
            } else {
                preparedFileId = support.requirePreparedFileId(latestState);
            }

            preparedFileLock = support.acquirePreparedFileFinalizationLock(preparedFileId);
            if (!latestState.isPrepareStored()) {
                cn.flying.dao.dto.File preparedFile = fileService.prepareStoreFileWithStableId(
                        userId,
                        latestState.getTargetFileId(),
                        preparedFileId,
                        latestState.getFileName(),
                        latestState.getFileSize());
                support.validatePreparedFile(latestState, preparedFile, userId);
                latestState.setDirectFinalizationStage(UploadSessionSupport.DIRECT_STAGE_PREPARE_STORED);
                latestState.setPrepareStored(true);
                redisStateManager.updateState(latestState);
            }
            return new DirectPreparedFinalizationReservation(
                    latestState, preparedFileId, preparedFileLock);
        } catch (RuntimeException exception) {
            support.releasePreparedFileFinalizationLock(preparedFileLock, preparedFileId);
            throw exception;
        } finally {
            support.releaseQuotaCompletionLock(quotaLock, tenantId);
        }
    }

    private record DirectPreparedFinalizationReservation(
            FileUploadState state,
            Long preparedFileId,
            RLock preparedFileLock
    ) {
    }

    private FileUploadState requireLatestPreparedCompletionState(
            Long userId,
            String clientId,
            FileUploadState expectedState,
            Long preparedFileId
    ) {
        FileUploadState latestState = support.requireLatestUploadState(userId, clientId, expectedState);
        if (!latestState.isPrepareStored()
                || !Objects.equals(latestState.getPreparedFileId(), preparedFileId)) {
            throw new GeneralException(ResultEnum.FILE_RECORD_ERROR, "上传会话 PREPARE 绑定发生变化");
        }
        return latestState;
    }

    private String generateDirectUploadFileParam(FileUploadState state) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("fileName", state.getFileName());
        params.put("fileSize", state.getFileSize());
        params.put("contentType", state.getContentType());
        params.put("uploadTime", state.getStartTime());
        params.put("chunkCount", state.getTotalChunks());
        params.put("chunkSize", state.getChunkSize());
        params.put("uploadMode", "DIRECT_MULTIPART");
        params.put("encryptionAlgorithm", "NONE");
        params.put("contentHash", support.requireContentHash(state.getContentHash()));
        return JsonConverter.toJson(params);
    }

    private cn.flying.dao.dto.File resolveDirectStoredFile(
            Long userId,
            FileUploadState state,
            List<DirectMultipartCompletedPartVO> completedParts,
            String fileParam
    ) {
        Long preparedFileId = state.getPreparedFileId();
        if (preparedFileId == null) {
            throw new GeneralException(ResultEnum.FILE_RECORD_ERROR, "直传会话缺少稳定 PREPARE 文件ID");
        }

        cn.flying.dao.dto.File persistedFile = fileService.getById(preparedFileId);
        validateDirectFileIdentity(state, persistedFile, userId);
        if (Objects.equals(persistedFile.getStatus(), FileUploadStatus.SUCCESS.getCode())) {
            recoverDirectSuccessCheckpoint(state, persistedFile);
            redisStateManager.updateState(state);
            return persistedFile;
        }
        if (!Objects.equals(persistedFile.getStatus(), FileUploadStatus.PREPARE.getCode())) {
            throw new GeneralException(ResultEnum.FILE_RECORD_ERROR, "直传目标文件状态不可恢复");
        }

        StoreFileResponse chainResult = resolveDirectChainCheckpoint(
                userId, state, completedParts, fileParam);
        cn.flying.dao.dto.File storedFile = fileService.persistDirectUploadedFile(
                userId,
                preparedFileId,
                state.getFileName(),
                state.getFileSize(),
                fileParam,
                chainResult,
                state.getClientId());
        validateDirectStoredFile(state, storedFile, userId, chainResult);
        state.setDirectFileId(storedFile.getId());
        state.setDirectFileHash(storedFile.getFileHash());
        state.setDirectTransactionHash(storedFile.getTransactionHash());
        state.setDirectFinalizationStage(UploadSessionSupport.DIRECT_STAGE_FILE_STORED);
        redisStateManager.updateState(state);
        return storedFile;
    }

    private StoreFileResponse resolveDirectChainCheckpoint(
            Long userId,
            FileUploadState state,
            List<DirectMultipartCompletedPartVO> completedParts,
            String fileParam
    ) {
        boolean hasFileHash = CommonUtils.isNotEmpty(state.getDirectFileHash());
        boolean hasTransactionHash = CommonUtils.isNotEmpty(state.getDirectTransactionHash());
        if (hasFileHash != hasTransactionHash) {
            throw new GeneralException(ResultEnum.FILE_RECORD_ERROR, "直传链检查点不完整");
        }
        if (hasFileHash) {
            if (!hasTrustedDirectChainStage(state.getDirectFinalizationStage())) {
                throw new GeneralException(ResultEnum.FILE_RECORD_ERROR, "直传链结果与最终化阶段不一致");
            }
            return new StoreFileResponse(state.getDirectTransactionHash(), state.getDirectFileHash());
        }
        if ((UploadSessionSupport.DIRECT_STAGE_FILE_STORED.equals(state.getDirectFinalizationStage())
                || UploadSessionSupport.DIRECT_STAGE_MANIFEST_STORED.equals(state.getDirectFinalizationStage()))) {
            throw new GeneralException(ResultEnum.FILE_RECORD_ERROR, "直传最终化阶段缺少链结果");
        }

        StoreFileResponse chainResult;
        try {
            chainResult = fileService.attestDirectUploadedFile(
                    userId,
                    state.getPreparedFileId(),
                    state.getFileName(),
                    completedParts,
                    fileParam,
                    state.getClientId());
        } catch (RuntimeException attestationError) {
            chainResult = recoverDirectChainResultAfterAttestationFailure(
                    userId,
                    state,
                    completedParts,
                    fileParam,
                    attestationError);
        }
        if (chainResult == null
                || CommonUtils.isEmpty(chainResult.fileHash())
                || CommonUtils.isEmpty(chainResult.transactionHash())) {
            support.retainFinalizationForManualReconciliation(
                    state,
                    "区块链存储返回无效且不可安全重放的结果");
            throw new GeneralException(ResultEnum.BLOCKCHAIN_ERROR, "区块链存储返回无效结果");
        }
        state.setDirectFileHash(chainResult.fileHash());
        state.setDirectTransactionHash(chainResult.transactionHash());
        state.setDirectFinalizationStage(UploadSessionSupport.DIRECT_STAGE_CHAIN_ATTESTED);
        redisStateManager.updateState(state);
        return chainResult;
    }

    private StoreFileResponse recoverDirectChainResultAfterAttestationFailure(
            Long userId,
            FileUploadState state,
            List<DirectMultipartCompletedPartVO> completedParts,
            String fileParam,
            RuntimeException attestationError
    ) {
        cn.flying.dao.dto.File persistedFile;
        FileService.FinalizationRecoveryPhase durablePhase;
        try {
            persistedFile = fileService.getById(state.getPreparedFileId());
            validateDirectFileIdentity(state, persistedFile, userId);
            if (Objects.equals(persistedFile.getStatus(), FileUploadStatus.SUCCESS.getCode())) {
                recoverDirectSuccessCheckpoint(state, persistedFile);
                redisStateManager.updateState(state);
                return new StoreFileResponse(
                        persistedFile.getTransactionHash(), persistedFile.getFileHash());
            }
            durablePhase = fileService.getFinalizationRecoveryPhase(
                    userId, state.getPreparedFileId());
        } catch (RuntimeException recoveryReadError) {
            support.retainFinalizationForManualReconciliation(
                    state, "链调用异常后 durable claim 无法读取或绑定");
            throw uncertainDirectChainResult(attestationError, recoveryReadError);
        }
        if (!Objects.equals(persistedFile.getStatus(), FileUploadStatus.PREPARE.getCode())) {
            support.retainFinalizationForManualReconciliation(
                    state, "链调用异常后 DB 目标状态不可恢复");
            throw uncertainDirectChainResult(attestationError, null);
        }
        if (durablePhase == FileService.FinalizationRecoveryPhase.NONE
                || durablePhase == FileService.FinalizationRecoveryPhase.CLAIMED) {
            state.setDirectFinalizationStage(UploadSessionSupport.DIRECT_STAGE_PREPARE_STORED);
            state.setStatus(UploadSessionSupport.UPLOAD_SESSION_STATUS_FINALIZATION_RECOVERY_PENDING);
            redisStateManager.updateState(state);
            log.warn("直传 durable claim 尚未进入链调用，保留同会话安全重试: clientId={}, preparedFileId={}, phase={}",
                    state.getClientId(), state.getPreparedFileId(), durablePhase);
            throw new RetryableException(
                    ResultEnum.SERVICE_UNAVAILABLE,
                    Map.of("reason", "direct finalization remains safely retryable before chain"));
        }
        if (durablePhase == FileService.FinalizationRecoveryPhase.CHAIN_ATTESTING) {
            state.setDirectFinalizationStage(UploadSessionSupport.DIRECT_STAGE_CHAIN_ATTESTING);
            support.retainFinalizationForManualReconciliation(
                    state, "链调用结果不确定，禁止自动重放");
            throw new GeneralException(
                    ResultEnum.BLOCKCHAIN_ERROR,
                    "直传链调用结果不确定，已转人工对账");
        }
        if (durablePhase != FileService.FinalizationRecoveryPhase.CHAIN_ATTESTED) {
            support.retainFinalizationForManualReconciliation(
                    state, "直传 durable claim 不足以证明链结果可恢复");
            throw uncertainDirectChainResult(attestationError, null);
        }
        try {
            StoreFileResponse recovered = fileService.attestDirectUploadedFile(
                    userId,
                    state.getPreparedFileId(),
                    state.getFileName(),
                    completedParts,
                    fileParam,
                    state.getClientId());
            if (recovered == null
                    || CommonUtils.isEmpty(recovered.fileHash())
                    || CommonUtils.isEmpty(recovered.transactionHash())) {
                throw new GeneralException(ResultEnum.BLOCKCHAIN_ERROR, "durable claim 链结果无效");
            }
            return recovered;
        } catch (RuntimeException recoveryError) {
            support.retainFinalizationForManualReconciliation(
                    state,
                    "链调用异常后 durable claim 无法安全恢复");
            log.error("直传链调用异常后已失败关闭并保留人工诊断: clientId={}",
                    state.getClientId(), recoveryError);
            throw uncertainDirectChainResult(attestationError, recoveryError);
        }
    }

    private GeneralException uncertainDirectChainResult(
            RuntimeException attestationError,
            RuntimeException recoveryError
    ) {
        GeneralException failure = new GeneralException(
                ResultEnum.FILE_RECORD_ERROR,
                Map.of(
                        "reason", "直传链结果不确定，已转人工对账",
                        "cause", attestationError.getClass().getSimpleName()));
        if (recoveryError != null) {
            failure.addSuppressed(recoveryError);
        }
        return failure;
    }

    private boolean hasTrustedDirectChainStage(String stage) {
        return UploadSessionSupport.DIRECT_STAGE_CHAIN_ATTESTED.equals(stage)
                || UploadSessionSupport.DIRECT_STAGE_FILE_STORED.equals(stage)
                || UploadSessionSupport.DIRECT_STAGE_MANIFEST_STORED.equals(stage);
    }

    private void recoverDirectSuccessCheckpoint(
            FileUploadState state,
            cn.flying.dao.dto.File persistedFile
    ) {
        requireDirectSuccessEvidence(state, persistedFile);
        state.setDirectFileId(persistedFile.getId());
        state.setDirectFileHash(persistedFile.getFileHash());
        state.setDirectTransactionHash(persistedFile.getTransactionHash());
        state.setDirectFinalizationStage(UploadSessionSupport.DIRECT_STAGE_FILE_STORED);
    }

    private void validateDirectFileIdentity(
            FileUploadState state,
            cn.flying.dao.dto.File file,
            Long userId
    ) {
        if (file == null
                || !Objects.equals(file.getId(), state.getPreparedFileId())
                || !Objects.equals(file.getUid(), userId)
                || !Objects.equals(file.getTenantId(), state.getTenantId())
                || (state.getTargetFileId() != null
                && !Objects.equals(state.getTargetFileId(), state.getPreparedFileId()))
                || !Objects.equals(file.getFileName(), state.getFileName())) {
            throw new GeneralException(ResultEnum.FILE_RECORD_ERROR, "稳定 PREPARE 文件与直传会话不一致");
        }
        Long fileSize = file.getFileSize();
        if (state.getFileSize() <= 0
                || fileSize == null
                || fileSize <= 0
                || fileSize.longValue() != state.getFileSize()) {
            throw new GeneralException(ResultEnum.FILE_RECORD_ERROR, "直传文件大小与会话不一致");
        }
    }

    private void requireDirectSuccessEvidence(
            FileUploadState state,
            cn.flying.dao.dto.File file
    ) {
        String contentHash = support.requireContentHash(file.getContentHash());
        if (!Objects.equals(contentHash, support.requireContentHash(state.getContentHash()))
                || CommonUtils.isEmpty(file.getFileHash())
                || CommonUtils.isEmpty(file.getTransactionHash())
                || (CommonUtils.isNotEmpty(state.getDirectFileHash())
                && !Objects.equals(state.getDirectFileHash(), file.getFileHash()))
                || (CommonUtils.isNotEmpty(state.getDirectTransactionHash())
                && !Objects.equals(state.getDirectTransactionHash(), file.getTransactionHash()))) {
            throw new GeneralException(ResultEnum.FILE_RECORD_ERROR, "直传 SUCCESS 证据与会话检查点不一致");
        }
    }

    private void validateDirectStoredFile(
            FileUploadState state,
            cn.flying.dao.dto.File storedFile,
            Long userId,
            StoreFileResponse chainResult
    ) {
        validateDirectFileIdentity(state, storedFile, userId);
        if (!Objects.equals(storedFile.getStatus(), FileUploadStatus.SUCCESS.getCode())
                || !Objects.equals(storedFile.getFileHash(), chainResult.fileHash())
                || !Objects.equals(storedFile.getTransactionHash(), chainResult.transactionHash())
                || !Objects.equals(support.requireContentHash(storedFile.getContentHash()),
                support.requireContentHash(state.getContentHash()))) {
            throw new GeneralException(ResultEnum.FILE_RECORD_ERROR, "直传文件落库结果与链检查点不一致");
        }
    }

    private ChunkManifestView resolveDirectManifest(
            Long userId,
            FileUploadState state,
            cn.flying.dao.dto.File storedFile,
            List<DirectMultipartCompletedPartVO> completedParts
    ) {
        ChunkManifestDraft draft = buildChunkManifestDraft(storedFile, state, completedParts);
        String expectedManifestHash = chunkManifestService.calculateManifestHash(draft);
        if (CommonUtils.isEmpty(expectedManifestHash)) {
            throw new GeneralException(ResultEnum.FILE_RECORD_ERROR, "无法计算直传 manifest hash");
        }

        Optional<ChunkManifestView> activeManifest = chunkManifestService.findActiveManifest(
                userId, storedFile.getId());
        ChunkManifestView manifest = activeManifest.orElseGet(() ->
                chunkManifestService.saveManifest(userId, storedFile.getId(), draft));
        if (manifest == null
                || !Objects.equals(manifest.fileId(), storedFile.getId())
                || !Objects.equals(manifest.fileHash(), storedFile.getFileHash())
                || !Objects.equals(manifest.manifestHash(), expectedManifestHash)
                || (CommonUtils.isNotEmpty(state.getDirectManifestHash())
                && !Objects.equals(state.getDirectManifestHash(), manifest.manifestHash()))) {
            throw new GeneralException(ResultEnum.FILE_RECORD_ERROR, "直传 manifest 与会话检查点不一致");
        }
        return manifest;
    }

    private ChunkManifestDraft buildChunkManifestDraft(
            cn.flying.dao.dto.File storedFile,
            FileUploadState state,
            List<DirectMultipartCompletedPartVO> completedParts) {
        List<ChunkManifestChunk> chunks = completedParts.stream()
                .sorted(Comparator.comparingInt(DirectMultipartCompletedPartVO::partIndex))
                .map(part -> new ChunkManifestChunk(
                        part.partIndex(),
                        part.plainHash(),
                        part.cipherHash(),
                        part.size(),
                        part.storagePath(),
                        "S3",
                        part.eTag(),
                        support.normalizeChecksumAlgorithm(part.checksumAlgorithm())
                ))
                .toList();
        return new ChunkManifestDraft(
                ChunkManifestCanonicalizer.SCHEMA_ID,
                storedFile.getFileHash(),
                ChunkManifestCanonicalizer.HASH_ALGORITHM,
                state.getChunkSize(),
                state.getFileSize(),
                null,
                "NONE",
                "S3",
                chunks
        );
    }
}
