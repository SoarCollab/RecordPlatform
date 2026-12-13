package cn.flying.service.file;

import cn.flying.common.constant.FileUploadStatus;
import cn.flying.common.constant.ResultEnum;
import cn.flying.common.exception.GeneralException;
import cn.flying.common.util.IdUtils;
import cn.flying.common.util.JsonConverter;
import cn.flying.dao.dto.File;
import cn.flying.dao.entity.ProofBundleIssuance;
import cn.flying.dao.mapper.ProofBundleIssuanceMapper;
import cn.flying.service.QuotaService;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import lombok.RequiredArgsConstructor;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

/**
 * Manages version-chain creation, parent-version restoration, version-group locking,
 * and proof-issuance superseding across file versions.
 */
@Service
@RequiredArgsConstructor
public class FileVersionChainService {

    private final RedissonClient redissonClient;
    private final QuotaService quotaService;
    private final TransactionTemplate transactionTemplate;
    private final ProofBundleIssuanceMapper proofBundleIssuanceMapper;

    /**
     * Creates a new PREPARE version linked to {@code parentFileId} under a version-group distributed lock.
     */
    public File createNewVersion(
            Long userId,
            Long parentFileId,
            String fileName,
            long fileSize,
            String contentType,
            FileRepositoryGateway repo,
            NewVersionCreator creator
    ) {
        File parentFile = validateVersionSourceFile(userId, parentFileId, repo);

        Long versionGroupId = parentFile.getVersionGroupId() != null ? parentFile.getVersionGroupId() : parentFile.getId();
        String lockKey = "file:version:" + versionGroupId;
        RLock lock = redissonClient.getLock(lockKey);

        try {
            if (!lock.tryLock(5, 30, TimeUnit.SECONDS)) {
                throw new GeneralException(ResultEnum.VERSION_CONFLICT);
            }
            try {
                File latestParentFile = validateVersionSourceFile(userId, parentFileId, repo);
                quotaService.checkUploadQuota(latestParentFile.getTenantId(), userId, fileSize);
                File createdVersion = transactionTemplate.execute(
                        status -> creator.create(userId, latestParentFile, versionGroupId, fileName, fileSize, contentType)
                );
                if (createdVersion == null) {
                    throw new GeneralException(ResultEnum.FAIL, "创建新版本失败");
                }
                return createdVersion;
            } finally {
                if (lock.isHeldByCurrentThread()) {
                    lock.unlock();
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new GeneralException(ResultEnum.VERSION_CONFLICT);
        }
    }

    /**
     * Creates the new PREPARE version row inside an active transaction and clears {@code is_latest} on predecessors.
     */
    public File doCreateNewVersion(
            Long userId,
            File parentFile,
            Long versionGroupId,
            String fileName,
            long fileSize,
            String contentType,
            FileRepositoryGateway repo
    ) {
        lockProofLifecycleVersionGroup(
                parentFile.getTenantId(),
                versionGroupId,
                "文件版本链不存在，无法创建新版本",
                repo);
        repo.baseMapper().clearLatestInChain(versionGroupId, parentFile.getTenantId());

        Long newId = IdUtils.nextEntityId();
        String normalizedContentType = contentType != null ? contentType : "application/octet-stream";
        String fileParam = JsonConverter.toJson(Map.of(
                "fileSize", Math.max(0L, fileSize),
                "contentType", normalizedContentType));
        int parentVersion = parentFile.getVersion() != null ? parentFile.getVersion() : 1;
        File newVersion = new File()
                .setId(newId)
                .setUid(userId)
                .setTenantId(parentFile.getTenantId())
                .setFileName(fileName)
                .setFileParam(fileParam)
                .setStatus(FileUploadStatus.PREPARE.getCode())
                .setVersion(parentVersion + 1)
                .setParentVersionId(parentFile.getId())
                .setIsLatest(1)
                .setVersionGroupId(versionGroupId);
        if (!repo.save(newVersion)) {
            throw new GeneralException(ResultEnum.FAIL, "创建新版本失败");
        }

        return newVersion;
    }

    /**
     * Restores a failed version's parent as latest so the version chain keeps an active latest version.
     */
    public void restoreParentVersionAsLatest(File failedVersion, FileRepositoryGateway repo) {
        Long parentVersionId = failedVersion.getParentVersionId();
        if (parentVersionId == null) {
            return;
        }

        File currentParent = repo.getById(parentVersionId);
        if (currentParent == null
                || !Objects.equals(currentParent.getUid(), failedVersion.getUid())
                || !Objects.equals(currentParent.getStatus(), FileUploadStatus.SUCCESS.getCode())) {
            throw new GeneralException(ResultEnum.FILE_RECORD_ERROR, "父版本不存在或不是可恢复的 SUCCESS");
        }
        if (Objects.equals(currentParent.getIsLatest(), 1)) {
            return;
        }

        LambdaUpdateWrapper<File> parentWrapper = new LambdaUpdateWrapper<File>()
                .eq(File::getId, parentVersionId)
                .eq(File::getUid, failedVersion.getUid())
                .eq(File::getStatus, FileUploadStatus.SUCCESS.getCode())
                .eq(File::getIsLatest, currentParent.getIsLatest());
        File parentUpdate = new File().setIsLatest(1);
        if (repo.update(parentUpdate, parentWrapper)) {
            return;
        }

        File latestParent = repo.getById(parentVersionId);
        if (latestParent == null
                || !Objects.equals(latestParent.getUid(), failedVersion.getUid())
                || !Objects.equals(latestParent.getStatus(), FileUploadStatus.SUCCESS.getCode())
                || !Objects.equals(latestParent.getIsLatest(), 1)) {
            throw new GeneralException(ResultEnum.FILE_RECORD_ERROR, "父版本 latest 恢复失败");
        }
    }

    /**
     * Marks older ACTIVE proof issuances in the same version group as SUPERSEDED after a newer version succeeds.
     */
    public void markOlderProofIssuancesSuperseded(File completedFile, FileRepositoryGateway repo) {
        if (completedFile.getVersionGroupId() == null
                || completedFile.getVersion() == null
                || completedFile.getVersion() <= 1) {
            return;
        }
        lockProofLifecycleVersionGroup(
                completedFile.getTenantId(),
                completedFile.getVersionGroupId(),
                "文件版本链不存在，无法推进 proof 状态",
                repo);
        List<Long> olderFileIds = repo.baseMapper().selectList(new LambdaQueryWrapper<File>()
                        .select(File::getId)
                        .eq(File::getTenantId, completedFile.getTenantId())
                        .eq(File::getVersionGroupId, completedFile.getVersionGroupId())
                        .lt(File::getVersion, completedFile.getVersion())
                        .eq(File::getStatus, FileUploadStatus.SUCCESS.getCode())
                        .eq(File::getDeleted, 0))
                .stream()
                .map(File::getId)
                .filter(Objects::nonNull)
                .toList();
        if (olderFileIds.isEmpty()) {
            return;
        }
        proofBundleIssuanceMapper.update(null, new LambdaUpdateWrapper<ProofBundleIssuance>()
                .eq(ProofBundleIssuance::getTenantId, completedFile.getTenantId())
                .in(ProofBundleIssuance::getFileId, olderFileIds)
                .eq(ProofBundleIssuance::getStatus, "ACTIVE")
                .set(ProofBundleIssuance::getStatus, "SUPERSEDED")
                .set(ProofBundleIssuance::getStatusReason, "newer_file_version")
                .setSql("status_version = status_version + 1"));
    }

    /**
     * Acquires the version-chain anchor lock before mutating a version 2+ file row.
     */
    public void lockProofLifecycleVersionGroupBeforeFileMutation(File file, FileRepositoryGateway repo) {
        if (file.getVersion() == null || file.getVersion() <= 1) {
            return;
        }
        lockProofLifecycleVersionGroup(
                file.getTenantId(),
                file.getVersionGroupId(),
                "文件版本链不存在，无法完成版本上传",
                repo);
    }

    /**
     * Locks the durable version-group anchor row and fails closed if the chain cannot be located.
     */
    public void lockProofLifecycleVersionGroup(
            Long tenantId,
            Long versionGroupId,
            String failureMessage,
            FileRepositoryGateway repo
    ) {
        if (tenantId == null || versionGroupId == null) {
            throw new GeneralException(ResultEnum.FILE_RECORD_ERROR, failureMessage);
        }
        Long anchorFileId = repo.baseMapper().lockVersionGroupForProofLifecycle(tenantId, versionGroupId);
        if (anchorFileId == null) {
            throw new GeneralException(ResultEnum.FILE_RECORD_ERROR, failureMessage);
        }
    }

    private File validateVersionSourceFile(Long userId, Long parentFileId, FileRepositoryGateway repo) {
        File parentFile = repo.getById(parentFileId);
        if (parentFile == null) {
            throw new GeneralException(ResultEnum.FILE_NOT_EXIST);
        }
        if (!parentFile.getUid().equals(userId)) {
            throw new GeneralException(ResultEnum.PERMISSION_UNAUTHORIZED);
        }
        if (!Objects.equals(parentFile.getStatus(), FileUploadStatus.SUCCESS.getCode())) {
            throw new GeneralException(ResultEnum.VERSION_SOURCE_INVALID);
        }
        if (parentFile.getIsLatest() != null && !Objects.equals(parentFile.getIsLatest(), 1)) {
            throw new GeneralException(ResultEnum.VERSION_SOURCE_INVALID, "只能基于最新版本创建新版本");
        }
        return parentFile;
    }

    /**
     * Callback invoked inside the version creation transaction so {@code FileServiceImpl#doCreateNewVersion} hooks stay active.
     */
    @FunctionalInterface
    public interface NewVersionCreator {
        File create(Long userId, File parentFile, Long versionGroupId, String fileName, long fileSize, String contentType);
    }
}
