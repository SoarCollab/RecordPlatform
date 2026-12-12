package cn.flying.service.impl;

import cn.flying.common.lock.DistributedLock;
import cn.flying.dao.vo.file.DirectUploadCompleteRequest;
import cn.flying.dao.vo.file.DirectUploadCompleteVO;
import cn.flying.dao.vo.file.DirectUploadSessionRequest;
import cn.flying.dao.vo.file.DirectUploadSessionVO;
import cn.flying.dao.vo.file.FileUploadState;
import cn.flying.dao.vo.file.FileUploadStatusVO;
import cn.flying.dao.vo.file.ProgressVO;
import cn.flying.dao.vo.file.ResumeUploadVO;
import cn.flying.dao.vo.file.StartUploadVO;
import cn.flying.dao.vo.file.UploadPolicyVO;
import cn.flying.service.FileService;
import cn.flying.service.FileUploadService;
import cn.flying.service.QuotaService;
import cn.flying.service.assistant.FileUploadRedisStateManager;
import cn.flying.service.encryption.EncryptionProperties;
import cn.flying.service.encryption.EncryptionStrategyFactory;
import cn.flying.service.encryption.FramedAeadWriter;
import cn.flying.service.manifest.ChunkManifestService;
import cn.flying.service.manifest.FramedManifestFinalizationService;
import cn.flying.service.remote.FileRemoteClient;
import cn.flying.service.upload.DirectUploadFinalizationService;
import cn.flying.service.upload.DirectUploadSessionService;
import cn.flying.service.upload.FileUploadPolicyRegistry;
import cn.flying.service.upload.LegacyChunkUploadService;
import cn.flying.service.upload.UploadCleanupRecoveryService;
import cn.flying.service.upload.UploadSessionSupport;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.Resource;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.concurrent.Executor;

/**
 * Facade delegating file upload orchestration across direct-upload, legacy chunked-upload,
 * and session cleanup/recovery collaborators.
 */
@Service
@Slf4j
@RequiredArgsConstructor
public class FileUploadServiceImpl implements FileUploadService {

    @Qualifier("fileProcessTaskExecutor")
    private final Executor fileProcessingExecutor;
    private final ApplicationEventPublisher eventPublisher;
    private final FileUploadRedisStateManager redisStateManager;
    private final EncryptionStrategyFactory encryptionStrategyFactory;
    private final EncryptionProperties encryptionProperties;
    private final FramedAeadWriter framedAeadWriter;
    private final FileService fileService;
    private final QuotaService quotaService;
    private final org.redisson.api.RedissonClient redissonClient;
    private final FileRemoteClient fileRemoteClient;
    private final ChunkManifestService chunkManifestService;
    private final FramedManifestFinalizationService framedManifestFinalizationService;

    @Resource
    private UploadSessionSupport uploadSessionSupport;
    @Resource
    private DirectUploadSessionService directUploadSessionService;
    @Resource
    private DirectUploadFinalizationService directUploadFinalizationService;
    @Resource
    private UploadCleanupRecoveryService uploadCleanupRecoveryService;
    @Resource
    private LegacyChunkUploadService legacyChunkUploadService;

    private volatile UploadSessionSupport fallbackSupport;
    private volatile DirectUploadFinalizationService fallbackDirectFinalizationService;
    private volatile UploadCleanupRecoveryService fallbackCleanupRecoveryService;
    private volatile DirectUploadSessionService fallbackDirectSessionService;
    private volatile LegacyChunkUploadService fallbackLegacyUploadService;

    /**
     * Ensures the local scratch directories exist when legacy proxy uploads are used.
     */
    @PostConstruct
    public void initialize() {
        try {
            Files.createDirectories(Paths.get(UploadSessionSupport.UPLOAD_BASE_DIR));
            Files.createDirectories(Paths.get(UploadSessionSupport.PROCESSED_BASE_DIR));
            log.info("The basic upload and processing directory has been ensured to exist");
        } catch (IOException e) {
            log.error("初始化基础目录失败", e);
            throw new RuntimeException("创建基础目录失败", e);
        }
    }

    /**
     * Scheduled expiration sweep across active and paused upload sessions.
     */
    @Scheduled(fixedDelay = 6 * 60 * 60 * 1000, initialDelay = 60 * 60 * 1000)
    @DistributedLock(key = "upload:session:cleanup", leaseTime = 3600)
    public void cleanupExpiredUploadSessions() {
        cleanupRecoveryService().cleanupExpiredUploadSessions();
    }

    /**
     * Returns the stable upload policy consumed by the frontend.
     */
    @Override
    public UploadPolicyVO getUploadPolicy() {
        return FileUploadPolicyRegistry.toView(UploadSessionSupport.MAX_FILE_SIZE_BYTES);
    }

    @Override
    public StartUploadVO startUpload(Long userId, String fileName, long fileSize, String contentType,
                                     String clientId, int chunkSize, int totalChunks) {
        return startUpload(userId, fileName, fileSize, contentType, clientId, chunkSize, totalChunks, null);
    }

    @Override
    public StartUploadVO startUpload(Long userId, String fileName, long fileSize, String contentType,
                                     String clientId, int chunkSize, int totalChunks, Long targetFileId) {
        return legacyUploadService().startUpload(
                userId, fileName, fileSize, contentType, clientId, chunkSize, totalChunks, targetFileId, encryptionProperties);
    }

    @Override
    public DirectUploadSessionVO startDirectUpload(Long userId, DirectUploadSessionRequest request) {
        return directSessionService().startDirectUpload(userId, request);
    }

    @Override
    public DirectUploadCompleteVO completeDirectUpload(Long userId, String clientId, DirectUploadCompleteRequest request) {
        return directFinalizationService().completeDirectUpload(userId, clientId, request);
    }

    @Override
    public boolean abortDirectUpload(Long userId, String clientId) {
        return directSessionService().abortDirectUpload(userId, clientId);
    }

    @Override
    public void uploadChunk(Long userId, String clientId, int chunkNumber, MultipartFile file) {
        legacyUploadService().uploadChunk(userId, clientId, chunkNumber, file, fileProcessingExecutor);
    }

    @Override
    public ProgressVO getUploadProgress(Long userId, String clientId) {
        return legacyUploadService().getUploadProgress(userId, clientId);
    }

    @Override
    public boolean cancelUpload(Long userId, String clientId) {
        return legacyUploadService().cancelUpload(userId, clientId);
    }

    @Override
    public void completeUpload(Long userId, String clientId) {
        legacyUploadService().completeUpload(userId, clientId, fileProcessingExecutor, eventPublisher, this);
    }

    @Override
    public void pauseUpload(Long userId, String clientId) {
        legacyUploadService().pauseUpload(userId, clientId);
    }

    @Override
    public ResumeUploadVO resumeUpload(Long userId, String clientId) {
        return legacyUploadService().resumeUpload(userId, clientId);
    }

    @Override
    public FileUploadStatusVO checkFileStatus(Long userId, String clientId) {
        return legacyUploadService().checkFileStatus(userId, clientId);
    }

    // === Private delegation shims preserving unit-test reflective hooks ===

    @SuppressWarnings("unused")
    private boolean cleanupUploadSessionInternal(String suid, String clientId) {
        return cleanupRecoveryService().cleanupUploadSessionInternal(suid, clientId);
    }

    @SuppressWarnings("unused")
    private Path getProcessedSessionDir(String suid, String clientId) {
        return support().getProcessedSessionDir(suid, clientId);
    }

    @SuppressWarnings("unused")
    private void cleanupDirectory(Path dirPath) throws IOException {
        support().cleanupDirectory(dirPath);
    }

    @SuppressWarnings("unused")
    private void initializeEncryptionState(FileUploadState state) {
        legacyUploadService().initializeEncryptionState(state, encryptionProperties);
    }

    @SuppressWarnings("unused")
    private void publishFileStorageEventAndMarkCompleted(
            Long userId,
            String suid,
            FileUploadState state,
            List<File> processedFiles,
            List<String> fileHashes
    ) {
        legacyUploadService().publishFileStorageEventAndMarkCompleted(
                userId, suid, state, processedFiles, fileHashes, eventPublisher, this);
    }

    @SuppressWarnings("unused")
    private void releaseUploadFinalizationLock(RLock lock, String clientId) {
        support().releaseUploadFinalizationLock(lock, clientId);
    }

    @SuppressWarnings("unused")
    private void releasePreparedFileFinalizationLock(RLock lock, Long preparedFileId) {
        support().releasePreparedFileFinalizationLock(lock, preparedFileId);
    }

    @SuppressWarnings("unused")
    private void releaseQuotaCompletionLock(RLock lock, Long tenantId) {
        support().releaseQuotaCompletionLock(lock, tenantId);
    }

    @SuppressWarnings("unused")
    private FileUploadState reserveQuotaAndPrepareStoreFile(Long userId, FileUploadState state) {
        return directFinalizationService().reserveQuotaAndPrepareStoreFile(userId, state);
    }

    @SuppressWarnings("unused")
    private boolean isSafeDirectUploadEtag(String eTag) {
        return support().isSafeDirectUploadEtag(eTag);
    }

    @SuppressWarnings("unused")
    private FileUploadState requireLatestCompletionState(
            Long userId,
            String clientId,
            FileUploadState initialState,
            int expectedChunks
    ) {
        return directFinalizationService().requireLatestCompletionState(
                userId, clientId, initialState, expectedChunks);
    }

    @SuppressWarnings("unused")
    private void requireCompleteChunkState(FileUploadState state, int expectedChunks) {
        directFinalizationService().requireCompleteChunkState(state, expectedChunks);
    }

    @SuppressWarnings("unused")
    private void recheckQuotaBeforeFinalProcessing(Long userId, FileUploadState state) {
        support().recheckQuotaBeforeFinalProcessing(userId, state);
    }

    @SuppressWarnings("unused")
    private boolean recoverLegacySuccessFinalization(Long userId, String suid, FileUploadState state) {
        return support().recoverLegacySuccessFinalization(userId, suid, state);
    }

    @SuppressWarnings("unused")
    private void processChunkWithSessionAndChunkLocks(
            String suid,
            FileUploadState expectedState,
            FileUploadState latestState,
            int chunkNumber,
            Path chunkPath,
            Path processedChunkPath,
            Path taskTempPath,
            String queuedHash
    ) {
        legacyUploadService().processChunkWithSessionAndChunkLocks(
                suid, expectedState, latestState, chunkNumber, chunkPath, processedChunkPath, taskTempPath, queuedHash);
    }

    @SuppressWarnings("unused")
    private String calculateChunkHashBase64(Path chunkPath) throws IOException {
        return support().calculateChunkHashBase64(chunkPath);
    }

    @SuppressWarnings("unused")
    private String canonicalSha256FromBase64Url(String value) {
        return support().canonicalSha256FromBase64Url(value);
    }

    @SuppressWarnings("unused")
    private void completeFileProcessing(String suid, FileUploadState state) throws IOException {
        legacyUploadService().completeFileProcessing(suid, state);
    }

    @SuppressWarnings("unused")
    private void appendKeyToFile(
            Path filePath,
            byte[] keyBytes,
            String expectedPlainHash,
            int chunkIndex
    ) throws IOException {
        legacyUploadService().appendKeyToFile(filePath, keyBytes, expectedPlainHash, chunkIndex);
    }

    @SuppressWarnings("unused")
    private String resolveOriginalContentHash(String suid, FileUploadState state) {
        return legacyUploadService().resolveOriginalContentHash(suid, state);
    }

    @SuppressWarnings("unused")
    private String generateFileParam(FileUploadState state) {
        return support().generateFileParam(state);
    }

    private UploadSessionSupport support() {
        if (uploadSessionSupport != null) {
            return uploadSessionSupport;
        }
        UploadSessionSupport instance = fallbackSupport;
        if (instance == null) {
            instance = new UploadSessionSupport(
                    redisStateManager,
                    fileService,
                    quotaService,
                    redissonClient,
                    fileRemoteClient,
                    framedManifestFinalizationService
            );
            fallbackSupport = instance;
        }
        return instance;
    }

    private DirectUploadFinalizationService directFinalizationService() {
        if (directUploadFinalizationService != null) {
            return directUploadFinalizationService;
        }
        DirectUploadFinalizationService instance = fallbackDirectFinalizationService;
        if (instance == null) {
            instance = new DirectUploadFinalizationService(
                    redisStateManager,
                    fileService,
                    quotaService,
                    fileRemoteClient,
                    chunkManifestService,
                    support()
            );
            fallbackDirectFinalizationService = instance;
        }
        return instance;
    }

    private UploadCleanupRecoveryService cleanupRecoveryService() {
        if (uploadCleanupRecoveryService != null) {
            return uploadCleanupRecoveryService;
        }
        UploadCleanupRecoveryService instance = fallbackCleanupRecoveryService;
        if (instance == null) {
            instance = new UploadCleanupRecoveryService(
                    redisStateManager,
                    fileService,
                    support(),
                    directFinalizationService()
            );
            fallbackCleanupRecoveryService = instance;
        }
        return instance;
    }

    private DirectUploadSessionService directSessionService() {
        if (directUploadSessionService != null) {
            return directUploadSessionService;
        }
        DirectUploadSessionService instance = fallbackDirectSessionService;
        if (instance == null) {
            instance = new DirectUploadSessionService(
                    redisStateManager,
                    fileRemoteClient,
                    support(),
                    cleanupRecoveryService()
            );
            fallbackDirectSessionService = instance;
        }
        return instance;
    }

    private LegacyChunkUploadService legacyUploadService() {
        if (legacyChunkUploadService != null) {
            return legacyChunkUploadService;
        }
        LegacyChunkUploadService instance = fallbackLegacyUploadService;
        if (instance == null) {
            instance = new LegacyChunkUploadService(
                    redisStateManager,
                    encryptionStrategyFactory,
                    framedAeadWriter,
                    support(),
                    directFinalizationService(),
                    cleanupRecoveryService()
            );
            fallbackLegacyUploadService = instance;
        }
        return instance;
    }
}
