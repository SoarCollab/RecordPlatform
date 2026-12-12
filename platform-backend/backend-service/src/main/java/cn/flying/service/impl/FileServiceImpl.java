package cn.flying.service.impl;

import cn.flying.dao.dto.File;
import cn.flying.dao.dto.FileShare;
import cn.flying.dao.mapper.FileMapper;
import cn.flying.dao.mapper.FileShareMapper;
import cn.flying.dao.mapper.FileSourceMapper;
import cn.flying.dao.mapper.ProofBundleIssuanceMapper;
import cn.flying.dao.vo.file.FileDecryptInfoVO;
import cn.flying.dao.vo.file.FileDownloadMetadataVO;
import cn.flying.dao.vo.file.FileShareVO;
import cn.flying.dao.vo.file.ShareFileVO;
import cn.flying.dao.vo.file.ShareInfoVO;
import cn.flying.dao.vo.file.UpdateShareVO;
import cn.flying.platformapi.request.StoreFileResponse;
import cn.flying.platformapi.response.DirectMultipartCompletedPartVO;
import cn.flying.service.FileService;
import cn.flying.service.QuotaService;
import cn.flying.service.ShareAuditService;
import cn.flying.service.file.FileCommandService;
import cn.flying.service.file.FileFinalizationClaimSupport;
import cn.flying.service.file.FileRepositoryGateway;
import cn.flying.service.file.FileVersionChainService;
import cn.flying.service.file.ShareCommandService;
import cn.flying.service.file.ShareDownloadMetadataService;
import cn.flying.service.file.ShareValidationSupport;
import cn.flying.service.key.FileKeyEnvelopeService;
import cn.flying.service.key.FileKeyGrantService;
import cn.flying.service.manifest.ChunkManifestService;
import cn.flying.service.manifest.backfill.ManifestGovernanceStatusService;
import cn.flying.service.remote.FileRemoteClient;
import cn.flying.service.saga.FileSagaOrchestrator;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import jakarta.annotation.Resource;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RedissonClient;
import org.springframework.cache.CacheManager;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;

/**
 * Facade delegating file lifecycle, version chain, share command, and share metadata
 * responsibilities to focused collaborators while preserving MyBatis-Plus and transaction boundaries.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class FileServiceImpl extends ServiceImpl<FileMapper, File> implements FileService {

    private final FileRemoteClient fileRemoteClient;
    private final FileSagaOrchestrator sagaOrchestrator;
    private final FileShareMapper fileShareMapper;
    private final FileSourceMapper fileSourceMapper;
    private final ShareAuditService shareAuditService;
    private final CacheManager cacheManager;
    private final RedissonClient redissonClient;
    private final TransactionTemplate transactionTemplate;
    private final QuotaService quotaService;
    private final FileKeyEnvelopeService fileKeyEnvelopeService;
    private final FileKeyGrantService fileKeyGrantService;
    private final ProofBundleIssuanceMapper proofBundleIssuanceMapper;
    private final ChunkManifestService chunkManifestService;
    private final ManifestGovernanceStatusService manifestGovernanceStatusService;

    @Resource
    private FileVersionChainService fileVersionChainService;
    @Resource
    private FileFinalizationClaimSupport fileFinalizationClaimSupport;
    @Resource
    private FileCommandService fileCommandService;
    @Resource
    private ShareValidationSupport shareValidationSupport;
    @Resource
    private ShareCommandService shareCommandService;
    @Resource
    private ShareDownloadMetadataService shareDownloadMetadataService;

    private volatile FileVersionChainService fallbackVersionChainService;
    private volatile FileFinalizationClaimSupport fallbackClaimSupport;
    private volatile FileCommandService fallbackCommandService;
    private volatile ShareValidationSupport fallbackShareValidation;
    private volatile ShareCommandService fallbackShareCommandService;
    private volatile ShareDownloadMetadataService fallbackShareDownloadMetadataService;

    private FileRepositoryGateway gateway() {
        return new FileRepositoryGateway() {
            @Override
            public File getById(Long id) {
                return FileServiceImpl.this.getById(id);
            }

            @Override
            public File getOne(Wrapper<File> queryWrapper) {
                return FileServiceImpl.this.getOne(queryWrapper);
            }

            @Override
            public List<File> list(Wrapper<File> queryWrapper) {
                return FileServiceImpl.this.list(queryWrapper);
            }

            @Override
            public long count(Wrapper<File> queryWrapper) {
                return FileServiceImpl.this.count(queryWrapper);
            }

            @Override
            public void page(Page<File> page, Wrapper<File> queryWrapper) {
                FileServiceImpl.this.page(page, queryWrapper);
            }

            @Override
            public boolean save(File entity) {
                return FileServiceImpl.this.save(entity);
            }

            @Override
            public boolean update(File entity, Wrapper<File> updateWrapper) {
                return FileServiceImpl.this.update(entity, updateWrapper);
            }

            @Override
            public boolean remove(Wrapper<File> wrapper) {
                return FileServiceImpl.this.remove(wrapper);
            }

            @Override
            public FileMapper baseMapper() {
                return FileServiceImpl.this.getBaseMapper();
            }
        };
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void prepareStoreFile(Long userId, String originFileName, long fileSize) {
        prepareStoreFile(userId, null, originFileName, fileSize);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void prepareStoreFile(Long userId, Long targetFileId, String originFileName, long fileSize) {
        Long preparedFileId = targetFileId != null ? targetFileId : cn.flying.common.util.IdUtils.nextEntityId();
        prepareStoreFileWithStableId(userId, targetFileId, preparedFileId, originFileName, fileSize);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public File prepareStoreFileWithStableId(Long userId, Long targetFileId, Long preparedFileId,
                                             String originFileName, long fileSize) {
        return commandService().prepareStoreFileWithStableId(
                userId, targetFileId, preparedFileId, originFileName, fileSize, gateway());
    }

    @Override
    public File storeFile(Long userId, String originFileName, List<java.io.File> fileList,
                          List<String> fileHashList, String fileParam) {
        return storeFile(userId, null, originFileName, fileList, fileHashList, fileParam);
    }

    @Override
    public File storeFile(Long userId, Long targetFileId, String originFileName,
                          List<java.io.File> fileList, List<String> fileHashList, String fileParam) {
        return storeFile(userId, targetFileId, originFileName, fileList, fileHashList, fileParam, null);
    }

    @Override
    public File storeFile(Long userId, Long targetFileId, String originFileName,
                          List<java.io.File> fileList, List<String> fileHashList,
                          String fileParam, String ownerToken) {
        return commandService().storeFile(
                userId, targetFileId, originFileName, fileList, fileHashList, fileParam, ownerToken, gateway());
    }

    @Override
    public File storeDirectUploadedFile(Long userId, Long preparedFileId, String originFileName, long fileSize,
                                        List<DirectMultipartCompletedPartVO> completedParts, String fileParam) {
        StoreFileResponse chainResult = attestDirectUploadedFile(
                userId, preparedFileId, originFileName, completedParts, fileParam);
        return persistDirectUploadedFile(
                userId, preparedFileId, originFileName, fileSize, fileParam, chainResult);
    }

    @Override
    public StoreFileResponse attestDirectUploadedFile(Long userId, Long preparedFileId,
                                                      String originFileName,
                                                      List<DirectMultipartCompletedPartVO> completedParts,
                                                      String fileParam) {
        return attestDirectUploadedFile(
                userId, preparedFileId, originFileName, completedParts, fileParam, null);
    }

    @Override
    public StoreFileResponse attestDirectUploadedFile(Long userId, Long preparedFileId,
                                                      String originFileName,
                                                      List<DirectMultipartCompletedPartVO> completedParts,
                                                      String fileParam,
                                                      String ownerToken) {
        return commandService().attestDirectUploadedFile(
                userId, preparedFileId, originFileName, completedParts, fileParam, ownerToken, gateway());
    }

    @Override
    public File persistDirectUploadedFile(Long userId, Long preparedFileId, String originFileName,
                                          long fileSize, String fileParam, StoreFileResponse chainResult) {
        return persistDirectUploadedFile(
                userId, preparedFileId, originFileName, fileSize, fileParam, chainResult, null);
    }

    @Override
    public File persistDirectUploadedFile(Long userId, Long preparedFileId, String originFileName,
                                          long fileSize, String fileParam, StoreFileResponse chainResult,
                                          String ownerToken) {
        return commandService().persistDirectUploadedFile(
                userId, preparedFileId, originFileName, fileSize, fileParam, chainResult, ownerToken, gateway());
    }

    @Override
    public boolean requiresManualFinalizationReconciliation(Long userId, Long preparedFileId) {
        return getFinalizationRecoveryPhase(userId, preparedFileId)
                == FinalizationRecoveryPhase.CHAIN_ATTESTING;
    }

    @Override
    public FinalizationRecoveryPhase getFinalizationRecoveryPhase(Long userId, Long preparedFileId) {
        return claimSupport().getFinalizationRecoveryPhase(userId, preparedFileId, gateway());
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void changeFileStatusByHash(Long userId, String fileHash, Integer fileStatus) {
        commandService().changeFileStatusByHash(userId, fileHash, fileStatus, gateway());
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void changeFileStatusById(Long userId, Long fileId, Integer fileStatus) {
        commandService().changeFileStatusById(userId, fileId, fileStatus, gateway());
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public boolean markFileUploadFailed(Long userId, Long fileId) {
        return commandService().markFileUploadFailed(userId, fileId, gateway());
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void deleteFiles(Long userId, List<String> identifiers) {
        commandService().deleteFiles(userId, identifiers, gateway());
    }

    @Override
    public List<File> getUserFilesList(Long userId) {
        return commandService().getUserFilesList(userId, gateway());
    }

    @Override
    public void getUserFilesPage(Long userId, Page<File> page) {
        commandService().getUserFilesPage(userId, page, gateway());
    }

    @Override
    public List<String> getFileAddress(Long userId, String fileHash) {
        return commandService().getFileAddress(userId, fileHash, gateway());
    }

    @Override
    public List<byte[]> getFile(Long userId, String fileHash) {
        return commandService().getFile(userId, fileHash, gateway());
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public String generateSharingCode(Long userId, List<String> fileHash, Integer expireMinutes, Integer shareType) {
        return shareCommandService().generateSharingCode(userId, fileHash, expireMinutes, shareType, gateway());
    }

    @Override
    public List<ShareFileVO> getShareFile(String sharingCode) {
        return shareDownloadMetadataService().getShareFile(sharingCode, gateway());
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void saveShareFile(List<String> sharingFileIdList, String shareCode, String clientIp) {
        shareCommandService().saveShareFile(sharingFileIdList, shareCode, clientIp, gateway());
    }

    @Override
    public IPage<FileShareVO> getUserShares(Long userId, Page<?> page) {
        return shareDownloadMetadataService().getUserShares(userId, page, gateway());
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void cancelShare(Long userId, String shareCode) {
        shareCommandService().cancelShare(userId, shareCode);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void updateShare(Long userId, UpdateShareVO updateVO) {
        shareCommandService().updateShare(userId, updateVO);
    }

    @Override
    public FileShare getShareByCode(String shareCode) {
        return shareDownloadMetadataService().getShareByCode(shareCode);
    }

    @Override
    public ShareInfoVO getShareInfo(String shareCode) {
        return shareDownloadMetadataService().getShareInfo(shareCode, gateway());
    }

    @Override
    public List<byte[]> getPublicFile(String shareCode, String fileHash) {
        return shareDownloadMetadataService().getPublicFile(shareCode, fileHash, gateway());
    }

    @Override
    public FileDecryptInfoVO getPublicFileDecryptInfo(String shareCode,
                                                      String fileHash,
                                                      String keyDeliveryProtocol,
                                                      String downloadSessionId,
                                                      String publicClientIdentity) {
        return shareDownloadMetadataService().getPublicFileDecryptInfo(
                shareCode, fileHash, keyDeliveryProtocol, downloadSessionId, publicClientIdentity, gateway());
    }

    @Override
    public FileDownloadMetadataVO getPublicFileDownloadMetadata(String shareCode,
                                                                String fileHash,
                                                                String keyDeliveryProtocol,
                                                                String downloadSessionId,
                                                                String publicClientIdentity) {
        return shareDownloadMetadataService().getPublicFileDownloadMetadata(
                shareCode, fileHash, keyDeliveryProtocol, downloadSessionId, publicClientIdentity, gateway());
    }

    @Override
    public List<byte[]> getSharedFileContent(Long userId, String shareCode, String fileHash) {
        return shareDownloadMetadataService().getSharedFileContent(userId, shareCode, fileHash, gateway());
    }

    @Override
    public FileDecryptInfoVO getSharedFileDecryptInfo(Long userId,
                                                      String shareCode,
                                                      String fileHash,
                                                      String keyDeliveryProtocol,
                                                      String downloadSessionId) {
        return shareDownloadMetadataService().getSharedFileDecryptInfo(
                userId, shareCode, fileHash, keyDeliveryProtocol, downloadSessionId, gateway());
    }

    @Override
    public FileDownloadMetadataVO getSharedFileDownloadMetadata(Long userId,
                                                                String shareCode,
                                                                String fileHash,
                                                                String keyDeliveryProtocol,
                                                                String downloadSessionId) {
        return shareDownloadMetadataService().getSharedFileDownloadMetadata(
                userId, shareCode, fileHash, keyDeliveryProtocol, downloadSessionId, gateway());
    }

    @Override
    public File createNewVersion(Long userId, Long parentFileId, String fileName, long fileSize, String contentType) {
        return versionChainService().createNewVersion(
                userId, parentFileId, fileName, fileSize, contentType, gateway(), this::doCreateNewVersion);
    }

    /**
     * Protected hook creating a new version row inside the version-creation transaction.
     */
    protected File doCreateNewVersion(Long userId, File parentFile, Long versionGroupId,
                                      String fileName, long fileSize, String contentType) {
        return versionChainService().doCreateNewVersion(
                userId, parentFile, versionGroupId, fileName, fileSize, contentType, gateway());
    }

    // === Private delegation shims preserving unit & integration test reflective hooks ===

    @SuppressWarnings("unused")
    private boolean casPreparedFileParam(Long fileId, Long userId, String oldFileParam, String nextFileParam) {
        return claimSupport().casPreparedFileParam(fileId, userId, oldFileParam, nextFileParam, gateway());
    }

    @SuppressWarnings("unused")
    private String requireContentHash(String fileParam) {
        return claimSupport().requireContentHash(fileParam);
    }

    @SuppressWarnings("unused")
    private void lockProofLifecycleVersionGroupBeforeFileMutation(File file) {
        versionChainService().lockProofLifecycleVersionGroupBeforeFileMutation(file, gateway());
    }

    @SuppressWarnings("unused")
    private void lockProofLifecycleVersionGroup(Long tenantId, Long versionGroupId, String failureMessage) {
        versionChainService().lockProofLifecycleVersionGroup(tenantId, versionGroupId, failureMessage, gateway());
    }

    @SuppressWarnings("unused")
    private void markOlderProofIssuancesSuperseded(File completedFile) {
        versionChainService().markOlderProofIssuancesSuperseded(completedFile, gateway());
    }

    private FileVersionChainService versionChainService() {
        if (fileVersionChainService != null) {
            return fileVersionChainService;
        }
        FileVersionChainService instance = fallbackVersionChainService;
        if (instance == null) {
            instance = new FileVersionChainService(
                    redissonClient,
                    quotaService,
                    transactionTemplate,
                    proofBundleIssuanceMapper
            );
            fallbackVersionChainService = instance;
        }
        return instance;
    }

    private FileFinalizationClaimSupport claimSupport() {
        if (fileFinalizationClaimSupport != null) {
            return fileFinalizationClaimSupport;
        }
        FileFinalizationClaimSupport instance = fallbackClaimSupport;
        if (instance == null) {
            instance = new FileFinalizationClaimSupport(
                    transactionTemplate,
                    fileKeyEnvelopeService,
                    versionChainService()
            );
            fallbackClaimSupport = instance;
        }
        return instance;
    }

    private FileCommandService commandService() {
        if (fileCommandService != null) {
            return fileCommandService;
        }
        FileCommandService instance = fallbackCommandService;
        if (instance == null) {
            instance = new FileCommandService(
                    fileRemoteClient,
                    sagaOrchestrator,
                    cacheManager,
                    claimSupport(),
                    versionChainService()
            );
            fallbackCommandService = instance;
        }
        return instance;
    }

    private ShareValidationSupport shareValidation() {
        if (shareValidationSupport != null) {
            return shareValidationSupport;
        }
        ShareValidationSupport instance = fallbackShareValidation;
        if (instance == null) {
            instance = new ShareValidationSupport(fileShareMapper);
            fallbackShareValidation = instance;
        }
        return instance;
    }

    private ShareCommandService shareCommandService() {
        if (shareCommandService != null) {
            return shareCommandService;
        }
        ShareCommandService instance = fallbackShareCommandService;
        if (instance == null) {
            instance = new ShareCommandService(
                    fileRemoteClient,
                    fileShareMapper,
                    fileSourceMapper,
                    shareAuditService,
                    fileKeyEnvelopeService,
                    shareValidation()
            );
            fallbackShareCommandService = instance;
        }
        return instance;
    }

    private ShareDownloadMetadataService shareDownloadMetadataService() {
        if (shareDownloadMetadataService != null) {
            return shareDownloadMetadataService;
        }
        ShareDownloadMetadataService instance = fallbackShareDownloadMetadataService;
        if (instance == null) {
            instance = new ShareDownloadMetadataService(
                    fileRemoteClient,
                    fileShareMapper,
                    fileKeyEnvelopeService,
                    fileKeyGrantService,
                    chunkManifestService,
                    manifestGovernanceStatusService,
                    shareValidation()
            );
            fallbackShareDownloadMetadataService = instance;
        }
        return instance;
    }
}
