package cn.flying.service.file;

import cn.flying.common.constant.ResultEnum;
import cn.flying.common.constant.ShareType;
import cn.flying.common.exception.GeneralException;
import cn.flying.common.tenant.TenantContext;
import cn.flying.common.util.CommonUtils;
import cn.flying.common.util.JsonConverter;
import cn.flying.dao.dto.File;
import cn.flying.dao.dto.FileShare;
import cn.flying.dao.mapper.FileShareMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Objects;

/**
 * Shared share-record resolution, tenant lookup, and validation helpers used by share command and metadata services.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ShareValidationSupport {

    private final FileShareMapper fileShareMapper;

    /**
     * Resolved share owner ID paired with the authoritative {@link FileShare} entity.
     */
    public record ShareAccessContext(Long ownerId, FileShare fileShare) {
    }

    /**
     * Resolves a share code's owning tenant using the mapper-scoped global lookup.
     */
    public Long findShareTenantIdGlobally(String shareCode) {
        return fileShareMapper.selectTenantIdByShareCodeGlobally(shareCode);
    }

    /**
     * Parses a JSON array of shared file hashes, returning an empty list on blank or malformed input.
     */
    public List<String> parseFileHashes(String fileHashesJson) {
        if (CommonUtils.isEmpty(fileHashesJson)) {
            return List.of();
        }
        try {
            String[] hashes = JsonConverter.parse(fileHashesJson, String[].class);
            return hashes != null ? Arrays.asList(hashes) : List.of();
        } catch (Exception e) {
            log.warn("解析文件哈希列表失败: {}", fileHashesJson);
            return List.of();
        }
    }

    /**
     * Rejects unsupported share types so unknown values cannot fall back to public visibility.
     */
    public void requireSupportedShareType(Integer shareType, ResultEnum errorType) {
        if (!Objects.equals(shareType, ShareType.PUBLIC.getCode())
                && !Objects.equals(shareType, ShareType.PRIVATE.getCode())) {
            throw new GeneralException(errorType, "分享类型必须是 0 或 1");
        }
    }

    /**
     * Validates active status, expiry, visibility, and file membership for a share access request.
     */
    public ShareAccessContext resolveShareAccess(String shareCode, String fileHash, ShareType requiredType) {
        int expiredCount = fileShareMapper.markAsExpiredIfNecessary(shareCode);
        FileShare fileShare = fileShareMapper.selectByShareCode(shareCode);
        if (fileShare != null) {
            if (expiredCount > 0) {
                fileShare.setStatus(FileShare.STATUS_EXPIRED);
            }
            requireSupportedShareType(fileShare.getShareType(), ResultEnum.FAIL);
            if (requiredType != null && !Objects.equals(fileShare.getShareType(), requiredType.getCode())) {
                throw new GeneralException(ResultEnum.PERMISSION_UNAUTHORIZED, "此分享需要登录后才能访问");
            }

            if (Objects.equals(fileShare.getStatus(), FileShare.STATUS_CANCELLED)) {
                throw new GeneralException(ResultEnum.FAIL, "分享已被取消");
            }

            if (Objects.equals(fileShare.getStatus(), FileShare.STATUS_EXPIRED)) {
                throw new GeneralException(ResultEnum.SHARE_EXPIRED);
            }

            if (!Objects.equals(fileShare.getStatus(), FileShare.STATUS_ACTIVE)) {
                throw new GeneralException(ResultEnum.FAIL, "分享状态无效");
            }

            Date now = new Date();
            if (fileShare.getExpireTime() != null && fileShare.getExpireTime().before(now)) {
                throw new GeneralException(ResultEnum.SHARE_EXPIRED);
            }

            List<String> fileHashes = parseFileHashes(fileShare.getFileHashes());
            if (!fileHashes.contains(fileHash)) {
                throw new GeneralException(ResultEnum.PERMISSION_UNAUTHORIZED, "该文件不在此分享中");
            }

            return new ShareAccessContext(fileShare.getUserId(), fileShare);
        }

        throw new GeneralException(ResultEnum.FAIL, "分享不存在");
    }

    /**
     * Queries shared files scoped to the share's owning tenant.
     */
    public List<File> listShareFilesInShareTenant(
            FileShare share,
            List<String> fileHashList,
            FileRepositoryGateway repo
    ) {
        Long shareTenantId = share.getTenantId() != null ? share.getTenantId() : 0L;
        return TenantContext.callWithTenantIsolation(shareTenantId, () -> {
            LambdaQueryWrapper<File> wrapper = new LambdaQueryWrapper<File>()
                    .eq(File::getUid, share.getUserId())
                    .in(File::getFileHash, fileHashList);
            return repo.list(wrapper);
        });
    }
}
