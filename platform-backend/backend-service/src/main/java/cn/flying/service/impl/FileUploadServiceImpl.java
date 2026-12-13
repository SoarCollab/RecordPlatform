package cn.flying.service.impl;

import cn.flying.common.lock.DistributedLock;
import cn.flying.dao.vo.file.DirectUploadCompleteRequest;
import cn.flying.dao.vo.file.DirectUploadCompleteVO;
import cn.flying.dao.vo.file.DirectUploadSessionRequest;
import cn.flying.dao.vo.file.DirectUploadSessionVO;
import cn.flying.dao.vo.file.FileUploadStatusVO;
import cn.flying.dao.vo.file.ProgressVO;
import cn.flying.dao.vo.file.ResumeUploadVO;
import cn.flying.dao.vo.file.StartUploadVO;
import cn.flying.dao.vo.file.UploadPolicyVO;
import cn.flying.service.FileUploadService;
import cn.flying.service.encryption.EncryptionProperties;
import cn.flying.service.upload.DirectUploadFinalizationService;
import cn.flying.service.upload.DirectUploadSessionService;
import cn.flying.service.upload.FileUploadPolicyRegistry;
import cn.flying.service.upload.LegacyChunkUploadService;
import cn.flying.service.upload.UploadCleanupRecoveryService;
import cn.flying.service.upload.UploadSessionSupport;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Paths;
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
    private final EncryptionProperties encryptionProperties;
    private final UploadSessionSupport uploadSessionSupport;
    private final DirectUploadSessionService directUploadSessionService;
    private final DirectUploadFinalizationService directUploadFinalizationService;
    private final UploadCleanupRecoveryService uploadCleanupRecoveryService;
    private final LegacyChunkUploadService legacyChunkUploadService;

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
        uploadCleanupRecoveryService.cleanupExpiredUploadSessions();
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
        return legacyChunkUploadService.startUpload(
                userId, fileName, fileSize, contentType, clientId, chunkSize, totalChunks, targetFileId, encryptionProperties);
    }

    @Override
    public DirectUploadSessionVO startDirectUpload(Long userId, DirectUploadSessionRequest request) {
        return directUploadSessionService.startDirectUpload(userId, request);
    }

    @Override
    public DirectUploadCompleteVO completeDirectUpload(Long userId, String clientId, DirectUploadCompleteRequest request) {
        return directUploadFinalizationService.completeDirectUpload(userId, clientId, request);
    }

    @Override
    public boolean abortDirectUpload(Long userId, String clientId) {
        return directUploadSessionService.abortDirectUpload(userId, clientId);
    }

    @Override
    public void uploadChunk(Long userId, String clientId, int chunkNumber, MultipartFile file) {
        legacyChunkUploadService.uploadChunk(userId, clientId, chunkNumber, file, fileProcessingExecutor);
    }

    @Override
    public ProgressVO getUploadProgress(Long userId, String clientId) {
        return legacyChunkUploadService.getUploadProgress(userId, clientId);
    }

    @Override
    public boolean cancelUpload(Long userId, String clientId) {
        return legacyChunkUploadService.cancelUpload(userId, clientId);
    }

    @Override
    public void completeUpload(Long userId, String clientId) {
        legacyChunkUploadService.completeUpload(userId, clientId, fileProcessingExecutor, eventPublisher, this);
    }

    @Override
    public void pauseUpload(Long userId, String clientId) {
        legacyChunkUploadService.pauseUpload(userId, clientId);
    }

    @Override
    public ResumeUploadVO resumeUpload(Long userId, String clientId) {
        return legacyChunkUploadService.resumeUpload(userId, clientId);
    }

    @Override
    public FileUploadStatusVO checkFileStatus(Long userId, String clientId) {
        return legacyChunkUploadService.checkFileStatus(userId, clientId);
    }
}
