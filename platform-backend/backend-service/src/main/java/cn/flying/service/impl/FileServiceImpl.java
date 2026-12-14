package cn.flying.service.impl;

import cn.flying.common.util.IdUtils;
import cn.flying.dao.dto.File;
import cn.flying.dao.dto.FileShare;
import cn.flying.dao.mapper.FileMapper;
import cn.flying.dao.vo.file.FileDecryptInfoVO;
import cn.flying.dao.vo.file.FileDownloadMetadataVO;
import cn.flying.dao.vo.file.FileShareVO;
import cn.flying.dao.vo.file.ShareFileVO;
import cn.flying.dao.vo.file.ShareInfoVO;
import cn.flying.dao.vo.file.UpdateShareVO;
import cn.flying.platformapi.request.StoreFileResponse;
import cn.flying.platformapi.response.DirectMultipartCompletedPartVO;
import cn.flying.service.FileService;
import cn.flying.service.file.FileCommandService;
import cn.flying.service.file.FileFinalizationClaimSupport;
import cn.flying.service.file.FileRepositoryGateway;
import cn.flying.service.file.FileVersionChainService;
import cn.flying.service.file.ShareCommandService;
import cn.flying.service.file.ShareDownloadMetadataService;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Facade delegating file lifecycle, version chain, share command, and share metadata
 * responsibilities to focused collaborators while preserving MyBatis-Plus and transaction boundaries.
 */
@Service
@RequiredArgsConstructor
public class FileServiceImpl extends ServiceImpl<FileMapper, File> implements FileService {

    private final FileVersionChainService fileVersionChainService;
    private final FileFinalizationClaimSupport fileFinalizationClaimSupport;
    private final FileCommandService fileCommandService;
    private final ShareCommandService shareCommandService;
    private final ShareDownloadMetadataService shareDownloadMetadataService;

    private final AtomicReference<FileRepositoryGateway> repositoryGatewayRef = new AtomicReference<>();

    /**
     * Exposes a MyBatis-Plus repository gateway lazily bound to this service instance (or its Mockito spy).
     */
    public FileRepositoryGateway repositoryGateway() {
        FileRepositoryGateway existing = repositoryGatewayRef.get();
        if (existing != null) {
            return existing;
        }
        FileRepositoryGateway created = new FileRepositoryGateway() {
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
        return repositoryGatewayRef.compareAndSet(null, created)
                ? created
                : repositoryGatewayRef.get();
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void prepareStoreFile(Long userId, String originFileName, long fileSize) {
        prepareStoreFile(userId, null, originFileName, fileSize);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void prepareStoreFile(Long userId, Long targetFileId, String originFileName, long fileSize) {
        Long preparedFileId = targetFileId != null ? targetFileId : IdUtils.nextEntityId();
        prepareStoreFileWithStableId(userId, targetFileId, preparedFileId, originFileName, fileSize);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public File prepareStoreFileWithStableId(Long userId, Long targetFileId, Long preparedFileId,
                                             String originFileName, long fileSize) {
        return fileCommandService.prepareStoreFileWithStableId(
                userId, targetFileId, preparedFileId, originFileName, fileSize, repositoryGateway());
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
        return fileCommandService.storeFile(
                userId, targetFileId, originFileName, fileList, fileHashList, fileParam, ownerToken,
                repositoryGateway());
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
        return fileCommandService.attestDirectUploadedFile(
                userId, preparedFileId, originFileName, completedParts, fileParam, ownerToken,
                repositoryGateway());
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
        return fileCommandService.persistDirectUploadedFile(
                userId, preparedFileId, originFileName, fileSize, fileParam, chainResult, ownerToken,
                repositoryGateway());
    }

    @Override
    public boolean requiresManualFinalizationReconciliation(Long userId, Long preparedFileId) {
        return getFinalizationRecoveryPhase(userId, preparedFileId)
                == FinalizationRecoveryPhase.CHAIN_ATTESTING;
    }

    @Override
    public FinalizationRecoveryPhase getFinalizationRecoveryPhase(Long userId, Long preparedFileId) {
        return fileFinalizationClaimSupport.getFinalizationRecoveryPhase(
                userId, preparedFileId, repositoryGateway());
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void changeFileStatusByHash(Long userId, String fileHash, Integer fileStatus) {
        fileCommandService.changeFileStatusByHash(userId, fileHash, fileStatus, repositoryGateway());
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void changeFileStatusById(Long userId, Long fileId, Integer fileStatus) {
        fileCommandService.changeFileStatusById(userId, fileId, fileStatus, repositoryGateway());
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public boolean markFileUploadFailed(Long userId, Long fileId) {
        return fileCommandService.markFileUploadFailed(userId, fileId, repositoryGateway());
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void deleteFiles(Long userId, List<String> identifiers) {
        fileCommandService.deleteFiles(userId, identifiers, repositoryGateway());
    }

    @Override
    public List<File> getUserFilesList(Long userId) {
        return fileCommandService.getUserFilesList(userId, repositoryGateway());
    }

    @Override
    public void getUserFilesPage(Long userId, Page<File> page) {
        fileCommandService.getUserFilesPage(userId, page, repositoryGateway());
    }

    @Override
    public List<String> getFileAddress(Long userId, String fileHash) {
        return fileCommandService.getFileAddress(userId, fileHash, repositoryGateway());
    }

    @Override
    public List<byte[]> getFile(Long userId, String fileHash) {
        return fileCommandService.getFile(userId, fileHash, repositoryGateway());
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public String generateSharingCode(Long userId, List<String> fileHash, Integer expireMinutes, Integer shareType) {
        return shareCommandService.generateSharingCode(
                userId, fileHash, expireMinutes, shareType, repositoryGateway());
    }

    @Override
    public List<ShareFileVO> getShareFile(String sharingCode) {
        return shareDownloadMetadataService.getShareFile(sharingCode, repositoryGateway());
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void saveShareFile(List<String> sharingFileIdList, String shareCode, String clientIp) {
        shareCommandService.saveShareFile(sharingFileIdList, shareCode, clientIp, repositoryGateway());
    }

    @Override
    public IPage<FileShareVO> getUserShares(Long userId, Page<?> page) {
        return shareDownloadMetadataService.getUserShares(userId, page, repositoryGateway());
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void cancelShare(Long userId, String shareCode) {
        shareCommandService.cancelShare(userId, shareCode);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void updateShare(Long userId, UpdateShareVO updateVO) {
        shareCommandService.updateShare(userId, updateVO);
    }

    @Override
    public FileShare getShareByCode(String shareCode) {
        return shareDownloadMetadataService.getShareByCode(shareCode);
    }

    @Override
    public ShareInfoVO getShareInfo(String shareCode) {
        return shareDownloadMetadataService.getShareInfo(shareCode, repositoryGateway());
    }

    @Override
    public List<byte[]> getPublicFile(String shareCode, String fileHash) {
        return shareDownloadMetadataService.getPublicFile(shareCode, fileHash, repositoryGateway());
    }

    @Override
    public FileDecryptInfoVO getPublicFileDecryptInfo(String shareCode,
                                                      String fileHash,
                                                      String keyDeliveryProtocol,
                                                      String downloadSessionId,
                                                      String publicClientIdentity) {
        return shareDownloadMetadataService.getPublicFileDecryptInfo(
                shareCode, fileHash, keyDeliveryProtocol, downloadSessionId, publicClientIdentity,
                repositoryGateway());
    }

    @Override
    public FileDownloadMetadataVO getPublicFileDownloadMetadata(String shareCode,
                                                                String fileHash,
                                                                String keyDeliveryProtocol,
                                                                String downloadSessionId,
                                                                String publicClientIdentity) {
        return shareDownloadMetadataService.getPublicFileDownloadMetadata(
                shareCode, fileHash, keyDeliveryProtocol, downloadSessionId, publicClientIdentity,
                repositoryGateway());
    }

    @Override
    public List<byte[]> getSharedFileContent(Long userId, String shareCode, String fileHash) {
        return shareDownloadMetadataService.getSharedFileContent(shareCode, fileHash, repositoryGateway());
    }

    @Override
    public FileDecryptInfoVO getSharedFileDecryptInfo(Long userId,
                                                      String shareCode,
                                                      String fileHash,
                                                      String keyDeliveryProtocol,
                                                      String downloadSessionId) {
        return shareDownloadMetadataService.getSharedFileDecryptInfo(
                userId, shareCode, fileHash, keyDeliveryProtocol, downloadSessionId, repositoryGateway());
    }

    @Override
    public FileDownloadMetadataVO getSharedFileDownloadMetadata(Long userId,
                                                                String shareCode,
                                                                String fileHash,
                                                                String keyDeliveryProtocol,
                                                                String downloadSessionId) {
        return shareDownloadMetadataService.getSharedFileDownloadMetadata(
                userId, shareCode, fileHash, keyDeliveryProtocol, downloadSessionId, repositoryGateway());
    }

    @Override
    public File createNewVersion(Long userId, Long parentFileId, String fileName, long fileSize, String contentType) {
        return fileVersionChainService.createNewVersion(
                userId, parentFileId, fileName, fileSize, contentType, repositoryGateway(),
                this::doCreateNewVersion);
    }

    /**
     * Protected hook creating a new version row inside the version-creation transaction.
     */
    protected File doCreateNewVersion(Long userId, File parentFile, Long versionGroupId,
                                      String fileName, long fileSize, String contentType) {
        return fileVersionChainService.doCreateNewVersion(
                userId, parentFile, versionGroupId, fileName, fileSize, contentType, repositoryGateway());
    }
}
