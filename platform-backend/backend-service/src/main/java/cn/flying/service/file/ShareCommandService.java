package cn.flying.service.file;

import cn.flying.api.utils.ResultUtils;
import cn.flying.common.constant.ResultEnum;
import cn.flying.common.constant.ShareType;
import cn.flying.common.exception.GeneralException;
import cn.flying.common.tenant.TenantContext;
import cn.flying.common.util.CommonUtils;
import cn.flying.common.util.Const;
import cn.flying.common.util.IdUtils;
import cn.flying.common.util.JsonConverter;
import cn.flying.dao.dto.File;
import cn.flying.dao.dto.FileShare;
import cn.flying.dao.dto.FileSource;
import cn.flying.dao.mapper.FileShareMapper;
import cn.flying.dao.mapper.FileSourceMapper;
import cn.flying.dao.vo.file.UpdateShareVO;
import cn.flying.platformapi.constant.Result;
import cn.flying.platformapi.request.CancelShareRequest;
import cn.flying.platformapi.request.ShareFilesRequest;
import cn.flying.service.ShareAuditService;
import cn.flying.service.key.FileKeyEnvelopeService;
import cn.flying.service.remote.FileRemoteClient;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Coordinates share creation, share file persistence into recipient accounts,
 * share cancellation, and share configuration updates.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ShareCommandService {

    private final FileRemoteClient fileRemoteClient;
    private final FileShareMapper fileShareMapper;
    private final FileSourceMapper fileSourceMapper;
    private final ShareAuditService shareAuditService;
    private final FileKeyEnvelopeService fileKeyEnvelopeService;
    private final ShareValidationSupport shareValidation;

    /**
     * Creates a share record after verifying ownership and generating the blockchain share code.
     */
    public String generateSharingCode(
            Long userId,
            List<String> fileHash,
            Integer expireMinutes,
            Integer shareType,
            FileRepositoryGateway repo
    ) {
        if (CommonUtils.isEmpty(fileHash)) {
            throw new GeneralException(ResultEnum.PARAM_ERROR, "文件列表不能为空");
        }
        if (expireMinutes == null || expireMinutes <= 0) {
            throw new GeneralException(ResultEnum.PARAM_ERROR, "过期时间必须为正数");
        }
        int validatedShareType = shareType != null ? shareType : ShareType.PUBLIC.getCode();
        shareValidation.requireSupportedShareType(validatedShareType, ResultEnum.PARAM_IS_INVALID);

        List<String> distinctHashes = fileHash.stream().distinct().toList();
        LambdaQueryWrapper<File> ownershipWrapper = new LambdaQueryWrapper<File>()
                .eq(File::getUid, userId)
                .in(File::getFileHash, distinctHashes);
        List<File> ownedFiles = repo.list(ownershipWrapper);
        Set<String> ownedHashes = ownedFiles == null
                ? Set.of()
                : ownedFiles.stream()
                        .map(File::getFileHash)
                        .filter(Objects::nonNull)
                        .collect(Collectors.toSet());
        if (!ownedHashes.containsAll(distinctHashes)) {
            throw new GeneralException(ResultEnum.PERMISSION_UNAUTHORIZED, "无权分享部分文件");
        }

        Result<String> result = fileRemoteClient.shareFiles(new ShareFilesRequest(
                String.valueOf(userId),
                fileHash,
                expireMinutes
        ));
        String sharingCode = ResultUtils.getData(result);
        if (CommonUtils.isEmpty(sharingCode)) {
            throw new GeneralException(ResultEnum.BLOCKCHAIN_ERROR, "区块链返回的分享码为空");
        }

        Long tenantId = TenantContext.getTenantId();
        Date expireTime = new Date(System.currentTimeMillis() + (long) expireMinutes * 60 * 1000L);

        boolean exists = shareValidation.findShareTenantIdGlobally(sharingCode) != null;
        if (exists) {
            throw new GeneralException(ResultEnum.BLOCKCHAIN_ERROR, "分享码冲突，请重试");
        }

        FileShare fileShare = new FileShare()
                .setTenantId(tenantId != null ? tenantId : 0L)
                .setUserId(userId)
                .setShareCode(sharingCode)
                .setShareType(validatedShareType)
                .setFileHashes(JsonConverter.toJson(fileHash))
                .setExpireTime(expireTime)
                .setAccessCount(0)
                .setStatus(FileShare.STATUS_ACTIVE)
                .setCreateTime(new Date());

        fileShareMapper.insert(fileShare);
        fileKeyEnvelopeService.saveShareEnvelopes(fileShare, ownedFiles, userId, "SHARE_CREATE");
        log.info("分享已生成: userId={}, shareId={}, shareType={}, fileCount={}",
                userId, fileShare.getId(), ShareType.fromCode(fileShare.getShareType()).getName(), fileHash.size());

        return sharingCode;
    }

    /**
     * Copies shared files into the authenticated recipient's workspace along with provenance and owner key envelopes.
     */
    public void saveShareFile(
            List<String> sharingFileIdList,
            String shareCode,
            String clientIp,
            FileRepositoryGateway repo
    ) {
        if (CommonUtils.isEmpty(sharingFileIdList)) {
            return;
        }
        FileShare fileShare = requireActiveShareForSave(shareCode);
        List<String> authorizedFileHashes = shareValidation.parseFileHashes(fileShare.getFileHashes());
        if (CommonUtils.isEmpty(authorizedFileHashes)) {
            throw new GeneralException(ResultEnum.FAIL, "分享文件为空");
        }

        String userIdStr = MDC.get(Const.ATTR_USER_ID);
        if (CommonUtils.isEmpty(userIdStr)) {
            throw new GeneralException(ResultEnum.USER_NOT_LOGGED_IN, "用户未登录，无法保存分享文件");
        }

        Long userId;
        try {
            userId = Long.valueOf(userIdStr);
        } catch (NumberFormatException e) {
            log.error("MDC 中的用户ID格式非法: {}", userIdStr);
            throw new GeneralException(ResultEnum.PARAM_ERROR, "用户ID格式非法");
        }

        List<File> fileList = listRequestedShareFiles(fileShare, sharingFileIdList, repo);
        validateRequestedShareFiles(fileShare, authorizedFileHashes, sharingFileIdList, fileList);

        final Long currentUserId = userId;
        fileList = fileList.stream()
                .filter(file -> !currentUserId.equals(file.getUid()))
                .toList();

        if (CommonUtils.isEmpty(fileList)) {
            throw new GeneralException(ResultEnum.PARAM_ERROR, "不能保存自己的文件");
        }

        Long defaultTenantId = TenantContext.getTenantIdOrDefault();
        Map<Long, List<Long>> fileIdsByTenant = new LinkedHashMap<>();
        for (File file : fileList) {
            if (file.getId() != null) {
                Long sourceTenantId = file.getTenantId() != null ? file.getTenantId() : defaultTenantId;
                fileIdsByTenant.computeIfAbsent(sourceTenantId, ignored -> new ArrayList<>()).add(file.getId());
            }
        }
        Map<String, FileSource> sourceByTenantAndFileId = new HashMap<>();
        for (Map.Entry<Long, List<Long>> entry : fileIdsByTenant.entrySet()) {
            Long sourceTenantId = entry.getKey();
            List<FileSource> fetchedSources = TenantContext.callWithTenantIsolation(
                    sourceTenantId,
                    () -> fileSourceMapper.selectByFileIds(entry.getValue(), sourceTenantId));
            if (fetchedSources != null) {
                for (FileSource fs : fetchedSources) {
                    if (fs != null && fs.getFileId() != null) {
                        sourceByTenantAndFileId.put(sourceTenantId + ":" + fs.getFileId(), fs);
                    }
                }
            }
        }

        List<FileSource> fileSources = new ArrayList<>();
        for (File file : fileList) {
            Long sourceFileId = file.getId();
            Long sourceUserId = file.getUid();
            Long originFileId = file.getOrigin();
            if (originFileId == null) {
                originFileId = sourceFileId;
            }

            int depth = 1;
            Long sourceTenantId = file.getTenantId() != null ? file.getTenantId() : defaultTenantId;
            FileSource sourceFileSource = sourceFileId != null
                    ? sourceByTenantAndFileId.get(sourceTenantId + ":" + sourceFileId)
                    : null;
            if (sourceFileSource != null) {
                depth = sourceFileSource.getDepth() + 1;
            }

            Long copiedFileId = IdUtils.nextEntityId();
            File copiedFile = copyShareFileForUser(file, userId, originFileId, copiedFileId);

            repo.save(copiedFile);
            fileKeyEnvelopeService.saveCopiedOwnerEnvelope(
                    file,
                    copiedFile,
                    fileShare,
                    userId,
                    userId,
                    "SHARE_SAVE_OWNER_ENVELOPE"
            );

            FileSource fileSource = new FileSource()
                    .setTenantId(TenantContext.getTenantIdOrDefault())
                    .setFileId(copiedFile.getId())
                    .setOriginFileId(originFileId)
                    .setSourceFileId(sourceFileId)
                    .setSourceUserId(sourceUserId)
                    .setShareCode(shareCode)
                    .setDepth(depth)
                    .setDeleted(0);
            fileSources.add(fileSource);

            if (CommonUtils.isNotEmpty(shareCode)) {
                shareAuditService.logShareSave(shareCode, userId, copiedFile.getFileHash(), copiedFile.getFileName(), clientIp);
            }
        }

        if (CommonUtils.isNotEmpty(fileSources)) {
            for (FileSource fs : fileSources) {
                fileSourceMapper.insert(fs);
            }
        }

        log.info("成功保存分享文件: userId={}, 文件数量={}", userId, fileList.size());
    }

    /**
     * Cancels a share both on-chain and in the database and revokes recipient key envelopes.
     */
    public void cancelShare(Long userId, String shareCode) {
        FileShare fileShare = fileShareMapper.selectByShareCode(shareCode);
        if (fileShare == null) {
            throw new GeneralException(ResultEnum.FAIL, "分享记录不存在");
        }
        if (!userId.equals(fileShare.getUserId())) {
            throw new GeneralException(ResultEnum.PERMISSION_UNAUTHORIZED, "无权操作此分享");
        }
        if (Objects.equals(fileShare.getStatus(), FileShare.STATUS_CANCELLED)) {
            throw new GeneralException(ResultEnum.FAIL, "分享已被取消");
        }

        Result<Boolean> result = fileRemoteClient.cancelShare(
                new CancelShareRequest(
                        shareCode,
                        String.valueOf(userId),
                        String.valueOf(userId)
                ));
        if (!ResultUtils.isSuccess(result) || !Boolean.TRUE.equals(ResultUtils.getData(result))) {
            throw new GeneralException(ResultEnum.BLOCKCHAIN_ERROR, "取消分享失败");
        }

        LambdaUpdateWrapper<FileShare> wrapper = new LambdaUpdateWrapper<FileShare>()
                .eq(FileShare::getShareCode, shareCode)
                .set(FileShare::getStatus, FileShare.STATUS_CANCELLED)
                .set(FileShare::getUpdateTime, new Date());
        fileShareMapper.update(null, wrapper);
        fileKeyEnvelopeService.revokeShareEnvelopes(fileShare, userId, "USER_CANCEL_SHARE");

        log.info("分享已取消: userId={}, shareId={}", userId, fileShare.getId());
    }

    /**
     * Updates visibility or expiration on an active or expired (non-cancelled) share.
     */
    public void updateShare(Long userId, UpdateShareVO updateVO) {
        if (updateVO.getShareType() != null) {
            shareValidation.requireSupportedShareType(updateVO.getShareType(), ResultEnum.PARAM_IS_INVALID);
        }
        if (updateVO.getShareType() == null && updateVO.getExtendMinutes() == null) {
            throw new GeneralException(ResultEnum.PARAM_IS_INVALID, "至少需要更新一项分享设置");
        }
        FileShare fileShare = fileShareMapper.selectByShareCode(updateVO.getShareCode());
        if (fileShare == null) {
            throw new GeneralException(ResultEnum.FAIL, "分享记录不存在");
        }
        if (!userId.equals(fileShare.getUserId())) {
            throw new GeneralException(ResultEnum.PERMISSION_UNAUTHORIZED, "无权操作此分享");
        }
        if (Objects.equals(fileShare.getStatus(), FileShare.STATUS_CANCELLED)) {
            throw new GeneralException(ResultEnum.FAIL, "分享已被取消，无法修改");
        }
        if (!Objects.equals(fileShare.getStatus(), FileShare.STATUS_ACTIVE)
                && !Objects.equals(fileShare.getStatus(), FileShare.STATUS_EXPIRED)) {
            throw new GeneralException(ResultEnum.FAIL, "分享状态无效");
        }

        LambdaUpdateWrapper<FileShare> wrapper = new LambdaUpdateWrapper<FileShare>()
                .eq(FileShare::getShareCode, updateVO.getShareCode())
                .eq(FileShare::getUserId, userId)
                .ne(FileShare::getStatus, FileShare.STATUS_CANCELLED);

        if (updateVO.getShareType() != null) {
            wrapper.set(FileShare::getShareType, updateVO.getShareType());
        }
        if (updateVO.getExtendMinutes() != null && updateVO.getExtendMinutes() > 0) {
            Date newExpireTime = new Date(System.currentTimeMillis() + (long) updateVO.getExtendMinutes() * 60 * 1000L);
            wrapper.set(FileShare::getExpireTime, newExpireTime)
                    .set(FileShare::getStatus, FileShare.STATUS_ACTIVE);
        }

        int updated = fileShareMapper.update(null, wrapper);
        if (updated != 1) {
            throw new GeneralException(ResultEnum.FAIL, "分享状态已变化，请刷新后重试");
        }
        log.info("分享设置已更新: userId={}, shareId={}", userId, fileShare.getId());
    }

    private FileShare requireActiveShareForSave(String shareCode) {
        if (CommonUtils.isBlank(shareCode)) {
            throw new GeneralException(ResultEnum.PARAM_IS_INVALID, "分享码不能为空");
        }

        Long shareTenantId = shareValidation.findShareTenantIdGlobally(shareCode);
        if (shareTenantId == null) {
            throw new GeneralException(ResultEnum.SHARE_NOT_FOUND);
        }
        FileShare share = TenantContext.callWithTenantIsolation(shareTenantId, () -> {
            int expiredCount = fileShareMapper.markAsExpiredIfNecessary(shareCode);
            FileShare current = fileShareMapper.selectByShareCode(shareCode);
            if (current != null && expiredCount > 0) {
                current.setStatus(FileShare.STATUS_EXPIRED);
            }
            return current;
        });

        if (share == null) {
            throw new GeneralException(ResultEnum.SHARE_NOT_FOUND);
        }
        if (Objects.equals(share.getStatus(), FileShare.STATUS_CANCELLED)) {
            throw new GeneralException(ResultEnum.SHARE_CANCELLED);
        }
        if (Objects.equals(share.getStatus(), FileShare.STATUS_EXPIRED)
                || (share.getExpireTime() != null && share.getExpireTime().before(new Date()))) {
            throw new GeneralException(ResultEnum.SHARE_EXPIRED);
        }
        if (!Objects.equals(share.getStatus(), FileShare.STATUS_ACTIVE)) {
            throw new GeneralException(ResultEnum.FAIL, "分享状态无效");
        }
        shareValidation.requireSupportedShareType(share.getShareType(), ResultEnum.FAIL);
        return share;
    }

    private List<File> listRequestedShareFiles(
            FileShare share,
            List<String> sharingFileIdList,
            FileRepositoryGateway repo
    ) {
        Long shareTenantId = share.getTenantId() != null ? share.getTenantId() : 0L;
        return TenantContext.callWithTenantIsolation(shareTenantId, () -> {
            LambdaQueryWrapper<File> wrapper = new LambdaQueryWrapper<File>()
                    .in(File::getId, sharingFileIdList);
            List<File> files = repo.list(wrapper);
            return files != null ? files : List.of();
        });
    }

    private void validateRequestedShareFiles(
            FileShare share,
            List<String> authorizedFileHashes,
            List<String> requestedFileIds,
            List<File> files
    ) {
        Set<String> requestedIds = new HashSet<>(requestedFileIds);
        Set<String> matchedIds = new HashSet<>();
        for (File file : files) {
            matchedIds.add(String.valueOf(file.getId()));
            if (!Objects.equals(file.getUid(), share.getUserId())
                    || !authorizedFileHashes.contains(file.getFileHash())) {
                throw new GeneralException(ResultEnum.PERMISSION_UNAUTHORIZED, "分享码未授权所选文件");
            }
        }
        if (!matchedIds.containsAll(requestedIds)) {
            throw new GeneralException(ResultEnum.PERMISSION_UNAUTHORIZED, "分享码未授权所选文件");
        }
    }

    private File copyShareFileForUser(
            File sourceFile,
            Long userId,
            Long originFileId,
            Long copiedFileId
    ) {
        return new File()
                .setId(copiedFileId)
                .setTenantId(TenantContext.getTenantIdOrDefault())
                .setUid(userId)
                .setOrigin(originFileId)
                .setSharedFromUserId(sourceFile.getUid())
                .setFileName(sourceFile.getFileName())
                .setClassification(sourceFile.getClassification())
                .setFileParam(sourceFile.getFileParam())
                .setFileHash(sourceFile.getFileHash())
                .setContentHash(sourceFile.getContentHash())
                .setTransactionHash(sourceFile.getTransactionHash())
                .setStatus(sourceFile.getStatus())
                .setDeleted(0)
                .setVersion(1)
                .setParentVersionId(null)
                .setIsLatest(1)
                .setVersionGroupId(copiedFileId);
    }
}
