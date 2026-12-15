package cn.flying.service.file;

import cn.flying.api.utils.ResultUtils;
import cn.flying.common.constant.FileUploadStatus;
import cn.flying.common.constant.ResultEnum;
import cn.flying.common.exception.GeneralException;
import cn.flying.common.util.CommonUtils;
import cn.flying.common.util.IdUtils;
import cn.flying.common.util.JsonConverter;
import cn.flying.common.util.SecurityUtils;
import cn.flying.dao.dto.File;
import cn.flying.platformapi.constant.Result;
import cn.flying.platformapi.request.StoreFileRequest;
import cn.flying.platformapi.request.StoreFileResponse;
import cn.flying.platformapi.response.DirectMultipartCompletedPartVO;
import cn.flying.platformapi.response.FileDetailVO;
import cn.flying.service.key.FileParamEnvelopeResult;
import cn.flying.service.remote.FileRemoteClient;
import cn.flying.service.saga.FileSagaOrchestrator;
import cn.flying.service.saga.FileUploadCommand;
import cn.flying.service.saga.FileUploadResult;
import cn.flying.service.support.StoredObjectReference;
import cn.flying.service.support.StoredObjectReferenceCodec;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Coordinates file preparation, saga/direct-upload persistence, status updates,
 * logical deletion with cache eviction, and owner file queries.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class FileCommandService {

    public static final long MAX_IN_MEMORY_TRANSFER_BYTES = 80L * 1024 * 1024;

    private final FileRemoteClient fileRemoteClient;
    private final FileSagaOrchestrator sagaOrchestrator;
    private final CacheManager cacheManager;
    private final FileFinalizationClaimSupport claimSupport;
    private final FileVersionChainService versionChainService;

    /**
     * Validates that a file's declared size fits within the bounded in-memory transfer limit.
     */
    public static void enforceInMemoryTransferLimit(File file) {
        Long fileSize = file.getFileSize();
        if (fileSize != null && fileSize > MAX_IN_MEMORY_TRANSFER_BYTES) {
            throw new GeneralException(ResultEnum.PARAM_ERROR,
                    "文件超过当前下载上限 (" + (MAX_IN_MEMORY_TRANSFER_BYTES / 1024 / 1024) + "MB)");
        }
    }

    /**
     * Prepares a stable PREPARE file row, reusing {@code targetFileId} when continuing a version chain.
     */
    public File prepareStoreFileWithStableId(
            Long userId,
            Long targetFileId,
            Long preparedFileId,
            String originFileName,
            long fileSize,
            FileRepositoryGateway repo
    ) {
        if (preparedFileId == null || preparedFileId <= 0) {
            throw new GeneralException(ResultEnum.PARAM_IS_INVALID, "PREPARE 文件ID无效");
        }
        if (targetFileId != null && !Objects.equals(targetFileId, preparedFileId)) {
            throw new GeneralException(ResultEnum.PARAM_IS_INVALID, "目标版本与 PREPARE 文件ID不一致");
        }

        File existing = repo.getById(preparedFileId);
        if (existing != null) {
            validatePreparedFileSnapshot(existing, userId, originFileName, fileSize);
            return existing;
        }
        if (targetFileId != null) {
            throw new GeneralException(ResultEnum.FILE_NOT_EXIST);
        }

        File file = new File()
                .setId(preparedFileId)
                .setUid(userId)
                .setFileName(originFileName)
                .setFileParam(buildPrepareFileParam(fileSize))
                .setStatus(FileUploadStatus.PREPARE.getCode())
                .setVersion(1)
                .setIsLatest(1)
                .setVersionGroupId(preparedFileId);
        if (!repo.save(file)) {
            throw new GeneralException(ResultEnum.FAIL, "PREPARE 文件创建失败");
        }
        return file;
    }

    /**
     * Executes legacy chunk storage + blockchain attestation under a durable file finalization claim.
     */
    public File storeFile(
            Long userId,
            Long targetFileId,
            String originFileName,
            List<java.io.File> fileList,
            List<String> fileHashList,
            String fileParam,
            String ownerToken,
            FileRepositoryGateway repo
    ) {
        if (CommonUtils.isEmpty(fileList)) {
            throw new GeneralException(ResultEnum.PARAM_ERROR, "File list cannot be empty");
        }

        File existingFile = claimSupport.resolvePrepareFileForStore(userId, targetFileId, originFileName, repo);
        FileParamEnvelopeResult envelopeResult = claimSupport.prepareFileParamEnvelope(fileParam);
        String sanitizedFileParam = envelopeResult.sanitizedFileParam();
        String contentHash = claimSupport.requireContentHash(sanitizedFileParam);

        String resolvedOwnerToken = claimSupport.normalizeFinalizationOwnerToken(
                ownerToken, FileFinalizationClaimSupport.FINALIZATION_MODE_LEGACY, existingFile.getId());
        String fingerprint = claimSupport.calculateLegacyFinalizationFingerprint(
                sanitizedFileParam, fileList, fileHashList);
        FileFinalizationClaimSupport.FinalizationClaimSnapshot claimSnapshot = claimSupport.claimFinalization(
                existingFile,
                userId,
                resolvedOwnerToken,
                FileFinalizationClaimSupport.FINALIZATION_MODE_LEGACY,
                fingerprint,
                sanitizedFileParam,
                repo);

        StoreFileResponse chainResult;
        if (FileFinalizationClaimSupport.FINALIZATION_PHASE_CHAIN_ATTESTED.equals(claimSnapshot.claim().phase())) {
            chainResult = claimSnapshot.claim().toChainResult();
        } else {
            if (FileFinalizationClaimSupport.FINALIZATION_PHASE_CHAIN_ATTESTING.equals(claimSnapshot.claim().phase())) {
                throw claimSupport.unresolvedFinalizationException(existingFile.getId());
            }

            String requestId = UUID.randomUUID().toString();
            FileUploadCommand cmd = FileUploadCommand.builder()
                    .requestId(requestId)
                    .fileId(existingFile.getId())
                    .userId(userId)
                    .tenantId(existingFile.getTenantId())
                    .fileName(existingFile.getFileName())
                    .fileParam(sanitizedFileParam)
                    .fileList(fileList)
                    .fileHashList(fileHashList)
                    .build();

            AtomicReference<FileFinalizationClaimSupport.FinalizationClaimSnapshot> durableClaim =
                    new AtomicReference<>(claimSnapshot);
            FileUploadResult result = sagaOrchestrator.executeUpload(
                    cmd,
                    () -> durableClaim.set(claimSupport.transitionFinalizationClaim(
                            existingFile,
                            userId,
                            durableClaim.get(),
                            FileFinalizationClaimSupport.FINALIZATION_PHASE_CHAIN_ATTESTING,
                            "",
                            "",
                            repo)),
                    attestedResult -> durableClaim.set(claimSupport.transitionFinalizationClaim(
                            existingFile,
                            userId,
                            durableClaim.get(),
                            FileFinalizationClaimSupport.FINALIZATION_PHASE_CHAIN_ATTESTED,
                            attestedResult.transactionHash(),
                            attestedResult.fileHash(),
                            repo)));

            if (!result.isSuccess()) {
                String errorMsg = result.getErrorMessage();
                throw new GeneralException(ResultEnum.FAIL, errorMsg != null ? errorMsg : "File upload failed");
            }
            chainResult = new StoreFileResponse(result.getTransactionHash(), result.getFileHash());
            if (!claimSupport.isValidDirectChainResult(chainResult)) {
                throw new GeneralException(ResultEnum.BLOCKCHAIN_ERROR, "区块链存储返回无效结果");
            }
            claimSnapshot = durableClaim.get();
            if (!FileFinalizationClaimSupport.FINALIZATION_PHASE_CHAIN_ATTESTED.equals(claimSnapshot.claim().phase())
                    || !Objects.equals(chainResult.transactionHash(), claimSnapshot.claim().txHash())
                    || !Objects.equals(chainResult.fileHash(), claimSnapshot.claim().fileHash())) {
                throw new GeneralException(
                        ResultEnum.FILE_RECORD_ERROR,
                        "Saga 链结果未持久化到 ATTESTED claim");
            }
        }

        return claimSupport.persistFinalizationSuccess(
                existingFile,
                userId,
                null,
                sanitizedFileParam,
                contentHash,
                chainResult,
                envelopeResult,
                claimSnapshot,
                repo);
    }

    /**
     * Attests a direct upload on-chain once under a durable finalization claim and persists the attested result.
     */
    public StoreFileResponse attestDirectUploadedFile(
            Long userId,
            Long preparedFileId,
            String originFileName,
            List<DirectMultipartCompletedPartVO> completedParts,
            String fileParam,
            String ownerToken,
            FileRepositoryGateway repo
    ) {
        if (CommonUtils.isEmpty(completedParts)) {
            throw new GeneralException(ResultEnum.PARAM_ERROR, "Stored parts cannot be empty");
        }
        if (preparedFileId == null) {
            throw new GeneralException(ResultEnum.PARAM_IS_INVALID, "PREPARE 文件ID不能为空");
        }

        File existingFile = claimSupport.resolvePrepareFileForStore(userId, preparedFileId, originFileName, repo);
        FileParamEnvelopeResult envelopeResult = claimSupport.prepareFileParamEnvelope(fileParam);
        String sanitizedFileParam = envelopeResult.sanitizedFileParam();
        claimSupport.requireContentHash(sanitizedFileParam);
        String resolvedOwnerToken = claimSupport.normalizeFinalizationOwnerToken(
                ownerToken, FileFinalizationClaimSupport.FINALIZATION_MODE_DIRECT, existingFile.getId());
        String fingerprint = claimSupport.calculateDirectFinalizationFingerprint(sanitizedFileParam, completedParts);
        FileFinalizationClaimSupport.FinalizationClaimSnapshot claimSnapshot = claimSupport.claimFinalization(
                existingFile,
                userId,
                resolvedOwnerToken,
                FileFinalizationClaimSupport.FINALIZATION_MODE_DIRECT,
                fingerprint,
                sanitizedFileParam,
                repo);
        if (FileFinalizationClaimSupport.FINALIZATION_PHASE_CHAIN_ATTESTED.equals(claimSnapshot.claim().phase())) {
            return claimSnapshot.claim().toChainResult();
        }
        if (FileFinalizationClaimSupport.FINALIZATION_PHASE_CHAIN_ATTESTING.equals(claimSnapshot.claim().phase())) {
            throw claimSupport.unresolvedFinalizationException(existingFile.getId());
        }
        claimSnapshot = claimSupport.transitionFinalizationClaim(
                existingFile,
                userId,
                claimSnapshot,
                FileFinalizationClaimSupport.FINALIZATION_PHASE_CHAIN_ATTESTING,
                "",
                "",
                repo);

        String fileContent = StoredObjectReferenceCodec.toChainContent(completedParts);
        Result<StoreFileResponse> result = fileRemoteClient.storeFileOnChainOnce(new StoreFileRequest(
                String.valueOf(userId),
                existingFile.getFileName(),
                sanitizedFileParam,
                fileContent
        ));
        StoreFileResponse chainResult = ResultUtils.getData(result);
        if (!claimSupport.isValidDirectChainResult(chainResult)) {
            throw new GeneralException(ResultEnum.BLOCKCHAIN_ERROR, "区块链存储返回无效结果");
        }
        FileFinalizationClaimSupport.FinalizationClaimSnapshot attestedSnapshot = claimSupport.transitionFinalizationClaim(
                existingFile,
                userId,
                claimSnapshot,
                FileFinalizationClaimSupport.FINALIZATION_PHASE_CHAIN_ATTESTED,
                chainResult.transactionHash(),
                chainResult.fileHash(),
                repo);
        return attestedSnapshot.claim().toChainResult();
    }

    /**
     * Completes a direct upload by consuming an owned ATTESTED claim into SUCCESS.
     */
    public File persistDirectUploadedFile(
            Long userId,
            Long preparedFileId,
            String originFileName,
            long fileSize,
            String fileParam,
            StoreFileResponse chainResult,
            String ownerToken,
            FileRepositoryGateway repo
    ) {
        if (preparedFileId == null || !claimSupport.isValidDirectChainResult(chainResult)) {
            throw new GeneralException(ResultEnum.PARAM_IS_INVALID, "直传文件检查点无效");
        }

        File existingFile = loadDirectFileByStableId(userId, preparedFileId, originFileName, repo);
        FileParamEnvelopeResult envelopeResult = claimSupport.prepareFileParamEnvelope(fileParam);
        String sanitizedFileParam = envelopeResult.sanitizedFileParam();
        String contentHash = claimSupport.requireContentHash(sanitizedFileParam);
        if (Objects.equals(existingFile.getStatus(), FileUploadStatus.SUCCESS.getCode())) {
            validatePersistedDirectFile(existingFile, chainResult, contentHash, fileSize);
            return existingFile.setFileSize(fileSize);
        }
        if (!Objects.equals(existingFile.getStatus(), FileUploadStatus.PREPARE.getCode())) {
            throw new GeneralException(ResultEnum.FILE_RECORD_ERROR, "直传目标文件状态不可恢复");
        }
        String resolvedOwnerToken = claimSupport.normalizeFinalizationOwnerToken(
                ownerToken, FileFinalizationClaimSupport.FINALIZATION_MODE_DIRECT, existingFile.getId());
        FileFinalizationClaimSupport.FinalizationClaimSnapshot claimSnapshot =
                claimSupport.requireOwnedAttestedClaim(
                        existingFile,
                        resolvedOwnerToken,
                        FileFinalizationClaimSupport.FINALIZATION_MODE_DIRECT,
                        chainResult);
        return claimSupport.persistFinalizationSuccess(
                existingFile,
                userId,
                fileSize,
                sanitizedFileParam,
                contentHash,
                chainResult,
                envelopeResult,
                claimSnapshot,
                repo);
    }

    /**
     * Updates a file's status by fileHash for the owning user.
     */
    public void changeFileStatusByHash(Long userId, String fileHash, Integer fileStatus, FileRepositoryGateway repo) {
        LambdaUpdateWrapper<File> wrapper = new LambdaUpdateWrapper<File>()
                .eq(File::getFileHash, fileHash)
                .eq(File::getUid, userId);
        File file = new File().setStatus(fileStatus);
        repo.update(file, wrapper);
    }

    /**
     * Updates a file's status by primary key for the owning user.
     */
    public void changeFileStatusById(Long userId, Long fileId, Integer fileStatus, FileRepositoryGateway repo) {
        LambdaUpdateWrapper<File> wrapper = new LambdaUpdateWrapper<File>()
                .eq(File::getId, fileId)
                .eq(File::getUid, userId);
        File file = new File().setStatus(fileStatus);
        repo.update(file, wrapper);
    }

    /**
     * Transitions a PREPARE file safely to FAIL when its claim has not entered an irreversible stage.
     */
    public boolean markFileUploadFailed(Long userId, Long fileId, FileRepositoryGateway repo) {
        if (fileId == null) {
            return false;
        }

        File targetFile = repo.getById(fileId);
        if (targetFile == null || !Objects.equals(targetFile.getUid(), userId)) {
            return false;
        }
        if (Objects.equals(targetFile.getStatus(), FileUploadStatus.FAIL.getCode())) {
            return true;
        }
        if (!Objects.equals(targetFile.getStatus(), FileUploadStatus.PREPARE.getCode())) {
            log.info("忽略非 PREPARE 文件的迟到失败回写: userId={}, fileId={}, status={}",
                    userId, fileId, targetFile.getStatus());
            return false;
        }
        versionChainService.lockProofLifecycleVersionGroupBeforeFileMutation(targetFile, repo);
        targetFile = repo.getById(fileId);
        if (targetFile == null
                || !Objects.equals(targetFile.getUid(), userId)
                || !Objects.equals(targetFile.getStatus(), FileUploadStatus.PREPARE.getCode())) {
            return false;
        }
        FileFinalizationClaimSupport.FinalizationClaim latestClaim;
        try {
            latestClaim = claimSupport.readFinalizationClaim(targetFile.getFileParam());
        } catch (RuntimeException malformedClaim) {
            log.warn("文件最终化 claim 无法解析，拒绝失败回写并保留现场: userId={}, fileId={}",
                    userId, fileId, malformedClaim);
            return false;
        }
        if (latestClaim != null && (!claimSupport.isValidFinalizationClaim(latestClaim)
                || !FileFinalizationClaimSupport.FINALIZATION_PHASE_CLAIMED.equals(latestClaim.phase()))) {
            log.warn("文件最终化 claim 已进入不可逆阶段，拒绝失败回写: userId={}, fileId={}, phase={}",
                    userId, fileId, latestClaim.phase());
            return false;
        }

        boolean shouldRestoreParentLatest = targetFile.getParentVersionId() != null
                && Objects.equals(targetFile.getIsLatest(), 1);

        File failUpdate = new File().setStatus(FileUploadStatus.FAIL.getCode());
        if (shouldRestoreParentLatest) {
            failUpdate.setIsLatest(0);
        }
        LambdaUpdateWrapper<File> failWrapper = claimSupport.preparedFileParamCasWrapper(
                targetFile.getId(), userId, targetFile.getFileParam());
        if (targetFile.getIsLatest() == null) {
            failWrapper.isNull(File::getIsLatest);
        } else {
            failWrapper.eq(File::getIsLatest, targetFile.getIsLatest());
        }
        if (!repo.update(failUpdate, failWrapper)) {
            log.info("文件状态已并发离开 PREPARE，跳过迟到失败回写: userId={}, fileId={}",
                    userId, fileId);
            return false;
        }

        if (shouldRestoreParentLatest) {
            versionChainService.restoreParentVersionAsLatest(targetFile, repo);
        }
        return true;
    }

    /**
     * Logically deletes user files by hash or ID and evicts user-scoped decrypt metadata cache entries.
     */
    public void deleteFiles(Long userId, List<String> identifiers, FileRepositoryGateway repo) {
        if (CommonUtils.isEmpty(identifiers)) {
            return;
        }

        List<String> fileHashes = new ArrayList<>();
        List<Long> fileIds = new ArrayList<>();
        for (String identifier : identifiers) {
            if (CommonUtils.isEmpty(identifier)) {
                continue;
            }
            String normalized = identifier.trim();
            if (normalized.isEmpty()) {
                continue;
            }

            // 对外暴露的文件 ID 是 AES/Base62 加密串（FileVO.id），必须先解密还原内部 ID；
            // 否则非纯数字标识会被当作 file_hash，删除静默匹配 0 行。
            Long externalId = IdUtils.fromExternalId(normalized);
            if (externalId != null) {
                fileIds.add(externalId);
                continue;
            }

            boolean allDigits = normalized.chars().allMatch(Character::isDigit);
            if (allDigits) {
                try {
                    fileIds.add(Long.parseLong(normalized));
                } catch (NumberFormatException ignored) {
                    fileHashes.add(normalized);
                }
            } else {
                fileHashes.add(normalized);
            }
        }

        if (fileHashes.isEmpty() && fileIds.isEmpty()) {
            return;
        }

        LambdaQueryWrapper<File> queryWrapper = new LambdaQueryWrapper<File>()
                .eq(File::getUid, userId)
                .and(w -> {
                    boolean hasCondition = false;
                    if (!fileHashes.isEmpty()) {
                        w.in(File::getFileHash, fileHashes);
                        hasCondition = true;
                    }
                    if (!fileIds.isEmpty()) {
                        if (hasCondition) {
                            w.or();
                        }
                        w.in(File::getId, fileIds);
                    }
                })
                .select(File::getFileHash);
        List<File> filesToDelete = repo.list(queryWrapper);
        if (filesToDelete.isEmpty()) {
            // 0 行不能当作删除成功，否则客户端会把“无匹配”误判为已完成。
            throw new GeneralException(ResultEnum.FILE_NOT_EXIST, "未找到可删除的文件");
        }

        LambdaUpdateWrapper<File> wrapper = new LambdaUpdateWrapper<File>()
                .eq(File::getUid, userId)
                .and(w -> {
                    boolean hasCondition = false;
                    if (!fileHashes.isEmpty()) {
                        w.in(File::getFileHash, fileHashes);
                        hasCondition = true;
                    }
                    if (!fileIds.isEmpty()) {
                        if (hasCondition) {
                            w.or();
                        }
                        w.in(File::getId, fileIds);
                    }
                });
        repo.remove(wrapper);

        evictFileDecryptInfoCache(userId, filesToDelete);
    }

    /**
     * Returns latest-version file metadata belonging to {@code userId}.
     */
    public List<File> getUserFilesList(Long userId, FileRepositoryGateway repo) {
        LambdaQueryWrapper<File> wrapper = new LambdaQueryWrapper<>();
        wrapper.eq(File::getUid, userId)
                .eq(File::getIsLatest, 1);
        return repo.list(wrapper);
    }

    /**
     * Populates a page of latest-version file metadata belonging to {@code userId}.
     */
    public void getUserFilesPage(Long userId, Page<File> page, FileRepositoryGateway repo) {
        LambdaQueryWrapper<File> wrapper = new LambdaQueryWrapper<>();
        wrapper.eq(File::getUid, userId)
                .eq(File::getIsLatest, 1);
        repo.page(page, wrapper);
    }

    /**
     * Resolves presigned object download URLs for a user's file (or any file for admins).
     */
    public List<String> getFileAddress(Long userId, String fileHash, FileRepositoryGateway repo) {
        if (!SecurityUtils.isAdmin()) {
            LambdaQueryWrapper<File> wrapper = new LambdaQueryWrapper<File>()
                    .eq(File::getUid, userId)
                    .eq(File::getFileHash, fileHash);
            if (repo.count(wrapper) == 0) {
                throw new GeneralException(ResultEnum.PERMISSION_UNAUTHORIZED);
            }
        }

        String userIdStr = String.valueOf(userId);
        Result<FileDetailVO> filePointer = fileRemoteClient.getFile(userIdStr, fileHash);
        FileDetailVO detailVO = ResultUtils.getData(filePointer);
        if (detailVO == null) {
            throw new GeneralException(ResultEnum.FAIL, "无法获取文件详情，文件可能不存在");
        }
        String fileContent = detailVO.content();
        if (CommonUtils.isEmpty(fileContent)) {
            throw new GeneralException(ResultEnum.FAIL, "文件内容为空");
        }
        List<StoredObjectReference> references = StoredObjectReferenceCodec.parseChainContent(fileContent);
        Result<List<String>> urlListResult = fileRemoteClient.getFileUrlListByHash(
                references.stream().map(StoredObjectReference::storagePath).toList(),
                references.stream().map(StoredObjectReference::cipherHash).toList()
        );
        return ResultUtils.getData(urlListResult);
    }

    /**
     * Fetches encrypted chunk bytes into memory after validating ownership and size bounds.
     */
    public List<byte[]> getFile(Long userId, String fileHash, FileRepositoryGateway repo) {
        validateAccessibleFileForInMemoryTransfer(userId, fileHash, repo);

        String userIdStr = String.valueOf(userId);
        Result<FileDetailVO> filePointer = fileRemoteClient.getFile(userIdStr, fileHash);
        FileDetailVO detailVO = ResultUtils.getData(filePointer);
        if (detailVO == null) {
            throw new GeneralException(ResultEnum.FAIL, "无法获取文件详情，文件可能不存在");
        }
        String fileContent = detailVO.content();
        if (CommonUtils.isEmpty(fileContent)) {
            throw new GeneralException(ResultEnum.FAIL, "文件内容为空");
        }
        List<StoredObjectReference> references = StoredObjectReferenceCodec.parseChainContent(fileContent);
        Result<List<byte[]>> fileListResult = fileRemoteClient.getFileListByHash(
                references.stream().map(StoredObjectReference::storagePath).toList(),
                references.stream().map(StoredObjectReference::cipherHash).toList()
        );
        return ResultUtils.getData(fileListResult);
    }

    private void validatePreparedFileSnapshot(File targetFile, Long userId, String originFileName, long fileSize) {
        if (!Objects.equals(targetFile.getUid(), userId)) {
            throw new GeneralException(ResultEnum.PERMISSION_UNAUTHORIZED);
        }
        if (!Objects.equals(targetFile.getStatus(), FileUploadStatus.PREPARE.getCode())) {
            throw new GeneralException(ResultEnum.VERSION_SOURCE_INVALID, "目标版本状态不允许上传");
        }
        if (CommonUtils.isNotEmpty(originFileName) && !Objects.equals(targetFile.getFileName(), originFileName)) {
            throw new GeneralException(ResultEnum.PARAM_ERROR, "上传文件名与目标版本不一致");
        }

        Long targetFileSize = targetFile.getFileSize();
        long resolvedSize = Math.max(0L, fileSize);
        if (targetFileSize != null && targetFileSize > 0 && targetFileSize.longValue() != resolvedSize) {
            throw new GeneralException(ResultEnum.PARAM_ERROR, "上传文件大小与目标版本不一致");
        }
    }

    private String buildPrepareFileParam(long fileSize) {
        long resolvedFileSize = Math.max(0L, fileSize);
        return JsonConverter.toJson(Map.of("fileSize", resolvedFileSize));
    }

    private File loadDirectFileByStableId(
            Long userId,
            Long preparedFileId,
            String originFileName,
            FileRepositoryGateway repo
    ) {
        File file = repo.getOne(new LambdaQueryWrapper<File>()
                .eq(File::getId, preparedFileId)
                .eq(File::getUid, userId)
                .eq(CommonUtils.isNotEmpty(originFileName), File::getFileName, originFileName));
        if (file == null) {
            throw new GeneralException(ResultEnum.FAIL, "File metadata not initialized for upload");
        }
        return file;
    }

    private void validatePersistedDirectFile(
            File existingFile,
            StoreFileResponse chainResult,
            String contentHash,
            long fileSize
    ) {
        Long persistedSize = existingFile.getFileSize();
        if (!Objects.equals(existingFile.getFileHash(), chainResult.fileHash())
                || !Objects.equals(existingFile.getTransactionHash(), chainResult.transactionHash())
                || !Objects.equals(existingFile.getContentHash(), contentHash)
                || fileSize <= 0
                || persistedSize == null
                || persistedSize <= 0
                || persistedSize.longValue() != fileSize) {
            throw new GeneralException(ResultEnum.FILE_RECORD_ERROR, "直传 SUCCESS 记录与会话检查点不一致");
        }
    }

    private void evictFileDecryptInfoCache(Long userId, List<File> files) {
        Cache cache = cacheManager.getCache("fileDecryptInfo");
        if (cache != null && CommonUtils.isNotEmpty(files)) {
            for (File file : files) {
                if (file != null && file.getFileHash() != null) {
                    cache.evict(userId + ":" + file.getFileHash());
                }
            }
        }
    }

    private void validateAccessibleFileForInMemoryTransfer(
            Long userId,
            String fileHash,
            FileRepositoryGateway repo
    ) {
        LambdaQueryWrapper<File> wrapper = new LambdaQueryWrapper<File>()
                .eq(File::getFileHash, fileHash)
                .last("LIMIT 1");
        if (!SecurityUtils.isAdmin()) {
            wrapper.eq(File::getUid, userId);
        }
        File file = repo.baseMapper().selectOne(wrapper);
        if (file == null) {
            throw new GeneralException(ResultEnum.PERMISSION_UNAUTHORIZED);
        }
        enforceInMemoryTransferLimit(file);
    }
}
