package cn.flying.service.file;

import cn.flying.api.utils.ResultUtils;
import cn.flying.common.constant.ResultEnum;
import cn.flying.common.constant.ShareType;
import cn.flying.common.exception.GeneralException;
import cn.flying.common.tenant.TenantContext;
import cn.flying.common.util.CommonUtils;
import cn.flying.common.util.JsonConverter;
import cn.flying.dao.dto.File;
import cn.flying.dao.dto.FileShare;
import cn.flying.dao.mapper.FileShareMapper;
import cn.flying.dao.vo.file.DownloadKeyGrantVO;
import cn.flying.dao.vo.file.FileDecryptInfoVO;
import cn.flying.dao.vo.file.FileDownloadMetadataVO;
import cn.flying.dao.vo.file.FileShareVO;
import cn.flying.dao.vo.file.ShareFileVO;
import cn.flying.dao.vo.file.ShareInfoVO;
import cn.flying.platformapi.constant.Result;
import cn.flying.platformapi.response.FileDetailVO;
import cn.flying.service.download.FileDownloadMetadataBuilder;
import cn.flying.service.download.FileDownloadMetadataBuilder.DownloadAccessBinding;
import cn.flying.service.key.FileKeyEnvelopeService;
import cn.flying.service.key.FileKeyGrantAccessKind;
import cn.flying.service.key.FileKeyGrantEnvelopeBinding;
import cn.flying.service.key.FileKeyGrantIssueContext;
import cn.flying.service.key.FileKeyGrantService;
import cn.flying.service.manifest.ChunkManifestService;
import cn.flying.service.manifest.backfill.ManifestGovernanceStatusService;
import cn.flying.service.remote.FileRemoteClient;
import cn.flying.service.support.StoredObjectReference;
import cn.flying.service.support.StoredObjectReferenceCodec;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

/**
 * Handles share queries, public/authenticated share downloads, and negotiated decryption/download metadata.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ShareDownloadMetadataService {

    private final FileRemoteClient fileRemoteClient;
    private final FileShareMapper fileShareMapper;
    private final FileKeyEnvelopeService fileKeyEnvelopeService;
    private final FileKeyGrantService fileKeyGrantService;
    private final ChunkManifestService chunkManifestService;
    private final ManifestGovernanceStatusService manifestGovernanceStatusService;
    private final ShareValidationSupport shareValidation;

    /**
     * Resolves shared file entries for a public share code.
     */
    public List<ShareFileVO> getShareFile(String sharingCode, FileRepositoryGateway repo) {
        Long shareTenantId = shareValidation.findShareTenantIdGlobally(sharingCode);
        if (shareTenantId == null) {
            throw new GeneralException(ResultEnum.SHARE_NOT_FOUND);
        }
        return TenantContext.callWithTenantIsolation(shareTenantId, () -> {
            FileShare share = requirePublicActiveShare(sharingCode);
            List<String> fileHashList = shareValidation.parseFileHashes(share.getFileHashes());
            if (CommonUtils.isEmpty(fileHashList)) {
                return List.of();
            }

            List<File> files = shareValidation.listShareFilesInShareTenant(share, fileHashList, repo);
            return files.stream().map(ShareFileVO::fromFile).toList();
        });
    }

    /**
     * Lists shares created by {@code userId} with resolved file names.
     */
    public IPage<FileShareVO> getUserShares(Long userId, Page<?> page, FileRepositoryGateway repo) {
        Long tenantId = TenantContext.getTenantId();

        LambdaQueryWrapper<FileShare> wrapper = new LambdaQueryWrapper<FileShare>()
                .eq(tenantId != null, FileShare::getTenantId, tenantId)
                .eq(FileShare::getUserId, userId)
                .orderByDesc(FileShare::getCreateTime);

        Page<FileShare> sharePage = new Page<>(page.getCurrent(), page.getSize());
        fileShareMapper.selectPage(sharePage, wrapper);

        List<FileShare> records = sharePage.getRecords();
        List<List<String>> parsedHashesList = new ArrayList<>(records.size());
        Set<String> allFileHashes = new LinkedHashSet<>();
        for (FileShare share : records) {
            List<String> fileHashes = shareValidation.parseFileHashes(share.getFileHashes());
            parsedHashesList.add(fileHashes);
            if (CommonUtils.isNotEmpty(fileHashes)) {
                allFileHashes.addAll(fileHashes);
            }
        }

        Map<String, List<String>> fileNamesByHash = new HashMap<>();
        if (!allFileHashes.isEmpty()) {
            LambdaQueryWrapper<File> fileWrapper = new LambdaQueryWrapper<File>()
                    .eq(File::getUid, userId)
                    .in(File::getFileHash, allFileHashes);
            for (File file : repo.list(fileWrapper)) {
                if (file.getFileHash() != null && file.getFileName() != null) {
                    fileNamesByHash
                            .computeIfAbsent(file.getFileHash(), ignored -> new ArrayList<>())
                            .add(file.getFileName());
                }
            }
        }

        List<FileShareVO> shareVOList = new ArrayList<>(records.size());
        for (int index = 0; index < records.size(); index++) {
            FileShare share = records.get(index);
            FileShareVO vo = convertFileShareToVO(share);
            List<String> fileHashes = parsedHashesList.get(index);
            if (CommonUtils.isNotEmpty(fileHashes)) {
                List<String> resolvedNames = new ArrayList<>();
                for (String hash : fileHashes) {
                    List<String> matched = fileNamesByHash.get(hash);
                    if (matched != null) {
                        resolvedNames.addAll(matched);
                    }
                }
                vo.setFileNames(resolvedNames);
            }
            shareVOList.add(vo);
        }

        Page<FileShareVO> result = new Page<>(page.getCurrent(), page.getSize());
        result.setRecords(shareVOList);
        result.setTotal(sharePage.getTotal());
        return result;
    }

    /**
     * Looks up share metadata by code within active or resolved tenant scope.
     */
    public FileShare getShareByCode(String shareCode) {
        if (TenantContext.isSet()) {
            return TenantContext.callWithTenantIsolation(
                    TenantContext.requireTenantId(),
                    () -> getShareByCodeInternal(shareCode));
        }
        Long shareTenantId = shareValidation.findShareTenantIdGlobally(shareCode);
        if (shareTenantId == null) {
            return null;
        }
        return TenantContext.callWithTenantIsolation(shareTenantId, () -> getShareByCodeInternal(shareCode));
    }

    /**
     * Builds share overview details for a public share code.
     */
    public ShareInfoVO getShareInfo(String shareCode, FileRepositoryGateway repo) {
        Long shareTenantId = shareValidation.findShareTenantIdGlobally(shareCode);
        if (shareTenantId == null) {
            return null;
        }
        return TenantContext.callWithTenantIsolation(
                shareTenantId,
                () -> getShareInfoInCurrentTenant(shareCode, repo));
    }

    /**
     * Downloads chunk bytes for a public share after enforcing transfer size bounds.
     */
    public List<byte[]> getPublicFile(String shareCode, String fileHash, FileRepositoryGateway repo) {
        return callWithPublicShareAccess(shareCode, fileHash, accessContext -> {
            validateOwnerFileForInMemoryTransfer(accessContext.ownerId(), fileHash, repo);

            Result<FileDetailVO> filePointer = fileRemoteClient.getFile(
                    String.valueOf(accessContext.ownerId()), fileHash);
            FileDetailVO detailVO = ResultUtils.getData(filePointer);
            if (detailVO == null) {
                throw new GeneralException(ResultEnum.FAIL, "无法获取文件详情");
            }
            String fileContent = detailVO.content();
            if (CommonUtils.isEmpty(fileContent)) {
                throw new GeneralException(ResultEnum.FAIL, "文件内容为空");
            }
            List<StoredObjectReference> references = StoredObjectReferenceCodec.parseChainContent(fileContent);
            Result<List<byte[]>> fileListResult = fileRemoteClient.getFileListByHash(
                    references.stream().map(StoredObjectReference::storagePath).toList(),
                    references.stream().map(StoredObjectReference::cipherHash).toList());
            List<byte[]> files = ResultUtils.getData(fileListResult);
            incrementShareAccessCount(accessContext);
            return files;
        });
    }

    /**
     * Resolves public-share decryption metadata using the negotiated key delivery protocol.
     */
    public FileDecryptInfoVO getPublicFileDecryptInfo(
            String shareCode,
            String fileHash,
            String keyDeliveryProtocol,
            String downloadSessionId,
            String publicClientIdentity,
            FileRepositoryGateway repo
    ) {
        return callWithPublicShareAccess(shareCode, fileHash, accessContext -> {
            File file = requireSharedOwnerFile(accessContext.ownerId(), fileHash, repo);
            return buildShareFileDecryptInfo(file, fileHash, accessContext, null,
                    keyDeliveryProtocol, downloadSessionId, publicClientIdentity, true, true);
        });
    }

    /**
     * Builds public-share manifest-driven download metadata.
     */
    public FileDownloadMetadataVO getPublicFileDownloadMetadata(
            String shareCode,
            String fileHash,
            String keyDeliveryProtocol,
            String downloadSessionId,
            String publicClientIdentity,
            FileRepositoryGateway repo
    ) {
        return callWithPublicShareAccess(shareCode, fileHash, accessContext -> {
            File file = requireSharedOwnerFile(accessContext.ownerId(), fileHash, repo);
            FileDecryptInfoVO decryptInfo = buildShareFileDecryptInfo(
                    file, fileHash, accessContext, null,
                    keyDeliveryProtocol, downloadSessionId, publicClientIdentity, true, false);
            DownloadAccessBinding accessBinding = new DownloadAccessBinding(
                    FileKeyGrantAccessKind.PUBLIC_SHARE.name(),
                    resolveDownloadTenantId(file, accessContext.fileShare()),
                    null,
                    accessContext.fileShare().getId(),
                    publicClientIdentity);
            return FileDownloadMetadataBuilder.build(
                    file,
                    fileHash,
                    decryptInfo,
                    () -> buildShareFileDecryptInfo(
                            file, fileHash, accessContext, null,
                            keyDeliveryProtocol, downloadSessionId,
                            publicClientIdentity, true, true),
                    accessBinding,
                    chunkManifestService,
                    manifestGovernanceStatusService,
                    fileRemoteClient);
        });
    }

    /**
     * Downloads chunk bytes for an authenticated share after enforcing transfer size bounds.
     */
    public List<byte[]> getSharedFileContent(
            String shareCode,
            String fileHash,
            FileRepositoryGateway repo
    ) {
        ShareValidationSupport.ShareAccessContext accessContext =
                shareValidation.resolveShareAccess(shareCode, fileHash, null);
        validateOwnerFileForInMemoryTransfer(accessContext.ownerId(), fileHash, repo);

        Result<FileDetailVO> filePointer = fileRemoteClient.getFile(String.valueOf(accessContext.ownerId()), fileHash);
        FileDetailVO detailVO = ResultUtils.getData(filePointer);
        if (detailVO == null) {
            throw new GeneralException(ResultEnum.FAIL, "无法获取文件详情");
        }
        String fileContent = detailVO.content();
        if (CommonUtils.isEmpty(fileContent)) {
            throw new GeneralException(ResultEnum.FAIL, "文件内容为空");
        }
        List<StoredObjectReference> references = StoredObjectReferenceCodec.parseChainContent(fileContent);
        Result<List<byte[]>> fileListResult = fileRemoteClient.getFileListByHash(
                references.stream().map(StoredObjectReference::storagePath).toList(),
                references.stream().map(StoredObjectReference::cipherHash).toList());
        List<byte[]> files = ResultUtils.getData(fileListResult);
        incrementShareAccessCount(accessContext);
        return files;
    }

    /**
     * Resolves authenticated-share decryption metadata using the negotiated key delivery protocol.
     */
    public FileDecryptInfoVO getSharedFileDecryptInfo(
            Long userId,
            String shareCode,
            String fileHash,
            String keyDeliveryProtocol,
            String downloadSessionId,
            FileRepositoryGateway repo
    ) {
        ShareValidationSupport.ShareAccessContext accessContext =
                shareValidation.resolveShareAccess(shareCode, fileHash, null);
        File file = requireSharedOwnerFile(accessContext.ownerId(), fileHash, repo);

        return buildShareFileDecryptInfo(file, fileHash, accessContext, userId,
                keyDeliveryProtocol, downloadSessionId, null, false, true);
    }

    /**
     * Builds authenticated-share manifest-driven download metadata.
     */
    public FileDownloadMetadataVO getSharedFileDownloadMetadata(
            Long userId,
            String shareCode,
            String fileHash,
            String keyDeliveryProtocol,
            String downloadSessionId,
            FileRepositoryGateway repo
    ) {
        ShareValidationSupport.ShareAccessContext accessContext =
                shareValidation.resolveShareAccess(shareCode, fileHash, null);
        File file = requireSharedOwnerFile(accessContext.ownerId(), fileHash, repo);
        FileDecryptInfoVO decryptInfo = buildShareFileDecryptInfo(
                file, fileHash, accessContext, userId,
                keyDeliveryProtocol, downloadSessionId, null, false, false);
        DownloadAccessBinding accessBinding = new DownloadAccessBinding(
                FileKeyGrantAccessKind.AUTHENTICATED_SHARE.name(),
                resolveDownloadTenantId(file, accessContext.fileShare()),
                userId,
                accessContext.fileShare().getId(),
                null);
        return FileDownloadMetadataBuilder.build(
                file,
                fileHash,
                decryptInfo,
                () -> buildShareFileDecryptInfo(
                        file, fileHash, accessContext, userId,
                        keyDeliveryProtocol, downloadSessionId, null, false, true),
                accessBinding,
                chunkManifestService,
                manifestGovernanceStatusService,
                fileRemoteClient);
    }

    private FileShare requirePublicActiveShare(String shareCode) {
        if (CommonUtils.isBlank(shareCode)) {
            throw new GeneralException(ResultEnum.PARAM_IS_INVALID, "分享码不能为空");
        }

        int expiredCount = fileShareMapper.markAsExpiredIfNecessary(shareCode);
        FileShare share = fileShareMapper.selectByShareCode(shareCode);
        if (share == null) {
            throw new GeneralException(ResultEnum.SHARE_NOT_FOUND);
        }
        if (expiredCount > 0) {
            share.setStatus(FileShare.STATUS_EXPIRED);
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
        if (!Objects.equals(share.getShareType(), ShareType.PUBLIC.getCode())) {
            throw new GeneralException(ResultEnum.PERMISSION_UNAUTHORIZED, "此分享需要登录后才能访问");
        }
        fileShareMapper.incrementAccessCountIfActive(shareCode);
        return share;
    }

    private FileShare getShareByCodeInternal(String shareCode) {
        int expiredCount = fileShareMapper.markAsExpiredIfNecessary(shareCode);

        FileShare fileShare = fileShareMapper.selectByShareCode(shareCode);
        if (fileShare != null) {
            if (expiredCount > 0) {
                fileShare.setStatus(FileShare.STATUS_EXPIRED);
            }
            if (Objects.equals(fileShare.getStatus(), FileShare.STATUS_ACTIVE)) {
                fileShareMapper.incrementAccessCountIfActive(shareCode);
            }
        }
        return fileShare;
    }

    private ShareInfoVO getShareInfoInCurrentTenant(String shareCode, FileRepositoryGateway repo) {
        int expiredCount = fileShareMapper.markAsExpiredIfNecessary(shareCode);
        FileShare fileShare = fileShareMapper.selectByShareCode(shareCode);
        if (fileShare == null) {
            return null;
        }
        if (expiredCount > 0) {
            fileShare.setStatus(FileShare.STATUS_EXPIRED);
        }

        if (Objects.equals(fileShare.getStatus(), FileShare.STATUS_CANCELLED)) {
            ShareInfoVO cancelled = new ShareInfoVO();
            cancelled.setShareCode(shareCode);
            cancelled.setStatus(FileShare.STATUS_CANCELLED);
            return cancelled;
        }
        if (Objects.equals(fileShare.getStatus(), FileShare.STATUS_EXPIRED)) {
            ShareInfoVO expired = new ShareInfoVO();
            expired.setShareCode(shareCode);
            expired.setStatus(FileShare.STATUS_EXPIRED);
            return expired;
        }
        if (!Objects.equals(fileShare.getStatus(), FileShare.STATUS_ACTIVE)) {
            throw new GeneralException(ResultEnum.FAIL, "分享状态无效");
        }

        if (fileShare.getExpireTime() != null && fileShare.getExpireTime().before(new Date())) {
            ShareInfoVO expired = new ShareInfoVO();
            expired.setShareCode(shareCode);
            expired.setStatus(FileShare.STATUS_EXPIRED);
            return expired;
        }

        if (!Objects.equals(fileShare.getShareType(), ShareType.PUBLIC.getCode())) {
            throw new GeneralException(ResultEnum.PERMISSION_UNAUTHORIZED, "此分享需要登录后才能访问");
        }
        fileShareMapper.incrementAccessCountIfActive(shareCode);

        List<String> fileHashes = shareValidation.parseFileHashes(fileShare.getFileHashes());
        if (CommonUtils.isEmpty(fileHashes)) {
            ShareInfoVO empty = new ShareInfoVO();
            empty.setShareCode(shareCode);
            empty.setStatus(ShareInfoVO.STATUS_EMPTY_FILES);
            return empty;
        }

        List<File> files = shareValidation.listShareFilesInShareTenant(fileShare, fileHashes, repo);

        ShareInfoVO info = new ShareInfoVO();
        info.setShareCode(fileShare.getShareCode());
        info.setShareType(fileShare.getShareType());
        info.setExpireTime(fileShare.getExpireTime());
        info.setFiles(files != null ? files.stream().map(ShareFileVO::fromFile).toList() : List.of());
        return info;
    }

    private <T> T callWithPublicShareAccess(
            String shareCode,
            String fileHash,
            Function<ShareValidationSupport.ShareAccessContext, T> action
    ) {
        Long shareTenantId = shareValidation.findShareTenantIdGlobally(shareCode);
        if (shareTenantId == null) {
            throw new GeneralException(ResultEnum.FAIL, "分享不存在");
        }
        return TenantContext.callWithTenantIsolation(shareTenantId, () -> {
            ShareValidationSupport.ShareAccessContext accessContext =
                    shareValidation.resolveShareAccess(shareCode, fileHash, ShareType.PUBLIC);
            return action.apply(accessContext);
        });
    }

    private FileDecryptInfoVO buildShareFileDecryptInfo(
            File file,
            String fileHash,
            ShareValidationSupport.ShareAccessContext accessContext,
            Long actorId,
            String keyDeliveryProtocol,
            String downloadSessionId,
            String publicClientIdentity,
            boolean publicAccess,
            boolean deliverKey
    ) {
        String fileParam = file.getFileParam();
        if (CommonUtils.isEmpty(fileParam)) {
            throw new GeneralException(ResultEnum.FAIL, "文件元数据不完整，缺少解密信息");
        }

        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> params = JsonConverter.parse(fileParam, Map.class);

            String initialKey = null;
            DownloadKeyGrantVO keyGrant = null;
            if (deliverKey && requiresInitialKey(params)) {
                FileKeyGrantEnvelopeBinding binding = fileKeyEnvelopeService.resolveShareGrantBinding(
                                file, fileHash, accessContext.fileShare())
                        .orElseThrow(() -> new GeneralException(ResultEnum.FAIL, "文件解密密钥不存在"));
                String protocol = normalizeKeyDeliveryProtocol(keyDeliveryProtocol);
                if (FileKeyGrantService.PROTOCOL_PLAINTEXT_V0.equals(protocol)) {
                    initialKey = fileKeyGrantService.deliverLegacyPlaintext(file, binding, actorId);
                } else {
                    FileKeyGrantAccessKind accessKind = publicAccess
                            ? FileKeyGrantAccessKind.PUBLIC_SHARE
                            : FileKeyGrantAccessKind.AUTHENTICATED_SHARE;
                    keyGrant = fileKeyGrantService.issue(new FileKeyGrantIssueContext(
                            file, binding, accessKind, actorId,
                            publicAccess ? publicClientIdentity : null, downloadSessionId));
                }
            }

            String fileName = (String) params.get("fileName");
            Long fileSize = params.get("fileSize") instanceof Number
                    ? ((Number) params.get("fileSize")).longValue() : null;
            String contentType = (String) params.get("contentType");
            Integer chunkCount = params.get("chunkCount") instanceof Number
                    ? ((Number) params.get("chunkCount")).intValue() : null;
            Long chunkSize = params.get("chunkSize") instanceof Number
                    ? ((Number) params.get("chunkSize")).longValue() : null;

            return new FileDecryptInfoVO(
                    initialKey,
                    keyGrant,
                    fileName != null ? fileName : file.getFileName(),
                    fileSize,
                    contentType,
                    chunkCount,
                    fileHash,
                    chunkSize
            );
        } catch (GeneralException e) {
            throw e;
        } catch (Exception e) {
            log.error("解析分享文件参数失败: fileId={}, shareId={}, errorType={}",
                    file.getId(), accessContext.fileShare().getId(), e.getClass().getSimpleName());
            throw new GeneralException(ResultEnum.FAIL, "解析文件元数据失败");
        }
    }

    private File requireSharedOwnerFile(Long ownerId, String fileHash, FileRepositoryGateway repo) {
        LambdaQueryWrapper<File> wrapper = new LambdaQueryWrapper<File>()
                .eq(File::getUid, ownerId)
                .eq(File::getFileHash, fileHash)
                .last("LIMIT 1");
        File file = repo.getOne(wrapper);
        if (file == null) {
            throw new GeneralException(ResultEnum.FAIL, "文件不存在");
        }
        return file;
    }

    private void validateOwnerFileForInMemoryTransfer(
            Long ownerId,
            String fileHash,
            FileRepositoryGateway repo
    ) {
        LambdaQueryWrapper<File> wrapper = new LambdaQueryWrapper<File>()
                .eq(File::getUid, ownerId)
                .eq(File::getFileHash, fileHash)
                .last("LIMIT 1");
        File file = repo.baseMapper().selectOne(wrapper);
        if (file == null) {
            throw new GeneralException(ResultEnum.PERMISSION_UNAUTHORIZED, "文件不存在或无权访问");
        }
        FileCommandService.enforceInMemoryTransferLimit(file);
    }

    private Long resolveDownloadTenantId(File file, FileShare fileShare) {
        if (file.getTenantId() != null) {
            return file.getTenantId();
        }
        if (fileShare != null && fileShare.getTenantId() != null) {
            return fileShare.getTenantId();
        }
        return TenantContext.getTenantIdOrDefault();
    }

    private String normalizeKeyDeliveryProtocol(String protocol) {
        if (!org.springframework.util.StringUtils.hasText(protocol)) {
            return FileKeyGrantService.PROTOCOL_GRANT_V1;
        }
        String normalized = protocol.trim().toLowerCase(Locale.ROOT);
        if (!FileKeyGrantService.PROTOCOL_GRANT_V1.equals(normalized)
                && !FileKeyGrantService.PROTOCOL_PLAINTEXT_V0.equals(normalized)) {
            throw new GeneralException(ResultEnum.PARAM_IS_INVALID, "KEY_DELIVERY_PROTOCOL_UNSUPPORTED");
        }
        return normalized;
    }

    private boolean requiresInitialKey(Map<String, Object> fileParam) {
        Object encryptionAlgorithm = fileParam.get("encryptionAlgorithm");
        return !(encryptionAlgorithm instanceof String algorithm && "NONE".equalsIgnoreCase(algorithm.trim()));
    }

    private void incrementShareAccessCount(ShareValidationSupport.ShareAccessContext accessContext) {
        if (accessContext.fileShare() != null) {
            fileShareMapper.incrementAccessCount(accessContext.fileShare().getShareCode());
        }
    }

    private FileShareVO convertFileShareToVO(FileShare fileShare) {
        FileShareVO vo = new FileShareVO();
        vo.setSharingCode(fileShare.getShareCode());
        vo.setFileHashes(shareValidation.parseFileHashes(fileShare.getFileHashes()));
        vo.setAccessCount(fileShare.getAccessCount());
        vo.setExpireTime(fileShare.getExpireTime());
        vo.setCreateTime(fileShare.getCreateTime());
        vo.setShareType(fileShare.getShareType());
        vo.setShareTypeDesc(ShareType.fromCode(fileShare.getShareType()).getName());

        int status = fileShare.getStatus();
        if (status == FileShare.STATUS_ACTIVE
                && fileShare.getExpireTime() != null
                && fileShare.getExpireTime().before(new Date())) {
            status = FileShare.STATUS_EXPIRED;
        }

        vo.setStatus(status);
        vo.setIsValid(status == FileShare.STATUS_ACTIVE);

        String statusDesc = switch (status) {
            case FileShare.STATUS_CANCELLED -> "已取消";
            case FileShare.STATUS_ACTIVE -> "有效";
            case FileShare.STATUS_EXPIRED -> "已过期";
            default -> "未知";
        };
        vo.setStatusDesc(statusDesc);

        return vo;
    }
}
