package cn.flying.service.upload;

import cn.flying.common.constant.ResultEnum;
import cn.flying.common.event.FileStorageEvent;
import cn.flying.common.exception.GeneralException;
import cn.flying.common.exception.RetryableException;
import cn.flying.common.tenant.TenantContext;
import cn.flying.common.util.CommonUtils;
import cn.flying.common.util.UidEncoder;
import cn.flying.dao.vo.file.FileUploadState;
import cn.flying.dao.vo.file.FileUploadStatusVO;
import cn.flying.dao.vo.file.ProgressVO;
import cn.flying.dao.vo.file.ResumeUploadVO;
import cn.flying.dao.vo.file.StartUploadVO;
import cn.flying.service.assistant.FileUploadRedisStateManager;
import cn.flying.service.encryption.ChunkEncryptionStrategy;
import cn.flying.service.encryption.ChunkFileHeader;
import cn.flying.service.encryption.EncryptionContext;
import cn.flying.service.encryption.EncryptionProperties;
import cn.flying.service.encryption.EncryptionStrategyFactory;
import cn.flying.service.encryption.FramedAeadCrypto;
import cn.flying.service.encryption.FramedAeadWriter;
import cn.flying.service.sunset.LegacyPathTelemetry;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.Resource;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import java.io.EOFException;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

/**
 * Legacy backend-proxied chunk upload collaborator, scheduled for sunset in favor of
 * presigned direct multipart upload ({@link DirectUploadSessionService}).
 *
 * @deprecated Scheduled for sunset; controlled via {@code upload.legacy-proxy.enabled}.
 */
@Deprecated(since = "Wave-E3", forRemoval = false)
@Slf4j
@Service
@RequiredArgsConstructor
public class LegacyChunkUploadService {

    private final FileUploadRedisStateManager redisStateManager;
    private final EncryptionStrategyFactory encryptionStrategyFactory;
    private final FramedAeadWriter framedAeadWriter;
    private final UploadSessionSupport support;
    private final UploadCleanupRecoveryService cleanupRecoveryService;

    @Value("${upload.legacy-proxy.enabled:true}")
    private volatile boolean legacyProxyEnabled = true;

    private volatile Boolean legacyProxyOverride;

    @Resource
    private ObjectProvider<Environment> environmentProvider;

    @Resource
    private ObjectProvider<MeterRegistry> meterRegistryProvider;

    private volatile MeterRegistry directMeterRegistry;

    /**
     * Enables or disables legacy backend-proxied chunk upload session creation via runtime/test hooks (primarily for tests).
     */
    public void setLegacyProxyEnabled(boolean legacyProxyEnabled) {
        this.legacyProxyOverride = legacyProxyEnabled;
    }

    /**
     * Clears the runtime override so the switch falls back to live {@link Environment}/{@code @Value} resolution.
     */
    public void clearLegacyProxyOverride() {
        this.legacyProxyOverride = null;
    }

    /**
     * Returns whether legacy backend-proxied chunk upload session creation is enabled,
     * resolving live Nacos/Spring {@link Environment} updates dynamically when present.
     */
    public boolean isLegacyProxyEnabled() {
        Boolean override = this.legacyProxyOverride;
        if (override != null) {
            return override;
        }
        Environment env = environmentProvider != null ? environmentProvider.getIfAvailable() : null;
        if (env != null) {
            try {
                Boolean resolved = env.getProperty("upload.legacy-proxy.enabled", Boolean.class);
                return resolved != null ? resolved : legacyProxyEnabled;
            } catch (RuntimeException ex) {
                log.warn("Invalid upload.legacy-proxy.enabled property value; falling back to {}", legacyProxyEnabled, ex);
            }
        }
        return legacyProxyEnabled;
    }

    /**
     * Injects a MeterRegistry instance directly for unit tests without a Spring container.
     */
    public void setMeterRegistry(MeterRegistry meterRegistry) {
        this.directMeterRegistry = meterRegistry;
    }

    /**
     * Starts or resumes a legacy backend-proxied chunk upload session.
     */
    public StartUploadVO startUpload(
            Long userId,
            String fileName,
            long fileSize,
            String contentType,
            String clientId,
            int chunkSize,
            int totalChunks,
            Long targetFileId,
            EncryptionProperties encryptionProperties
    ) {
        ensureLegacyProxyEnabled("startUpload");
        String suid = UidEncoder.encodeUid(String.valueOf(userId));
        Long tenantId = TenantContext.getTenantId();
        String fileClientKey = fileName + "_" + suid;

        if (!support.isValidFileName(fileName)) {
            throw new GeneralException("文件名包含非法字符");
        }
        if (fileSize <= 0) {
            throw new GeneralException("文件大小必须大于0");
        }
        if (fileSize > UploadSessionSupport.MAX_FILE_SIZE_BYTES) {
            throw new GeneralException("文件大小超过限制 (" + (UploadSessionSupport.MAX_FILE_SIZE_BYTES / 1024 / 1024 / 1024) + "GB)");
        }
        if (chunkSize <= 0 || chunkSize > UploadSessionSupport.MAX_CHUNK_SIZE_BYTES) {
            throw new GeneralException("分片大小必须在 1B 到 " + (UploadSessionSupport.MAX_CHUNK_SIZE_BYTES / 1024 / 1024) + "MB 之间");
        }
        support.validateUploadPlan(fileSize, chunkSize, totalChunks);
        FileUploadPolicyRegistry.validate(fileName, contentType);
        String normalizedContentType = FileUploadPolicyRegistry.normalizeForPersistence(contentType);
        support.validateUploadTargetFile(userId, fileName, fileSize, targetFileId);

        boolean hasProvidedClientId = !CommonUtils.isBlank(clientId);
        if (hasProvidedClientId) {
            FileUploadState existingByClientId = redisStateManager.getState(clientId);
            if (existingByClientId != null) {
                support.validateUploadOwnership(userId, existingByClientId, clientId);
                support.rejectUnsupportedRecoverySchema(existingByClientId);
                if (!Objects.equals(existingByClientId.getFileName(), fileName) || existingByClientId.getFileSize() != fileSize) {
                    throw new GeneralException("客户端ID与上传会话不匹配");
                }
                if (!support.isSessionTargetMatched(existingByClientId, targetFileId)) {
                    throw new GeneralException(ResultEnum.PARAM_ERROR, "客户端ID与上传目标不匹配");
                }

                log.info("发现可恢复的上传会话(显式 clientId): 客户端ID={}, 文件客户端键={}", clientId, fileClientKey);
                redisStateManager.removePausedSession(clientId);
                redisStateManager.updateLastActivityTime(clientId);
                return createResumeDto(existingByClientId);
            }
        } else {
            String existClientId = redisStateManager.getSessionIdByFileClientKey(
                    tenantId, fileName, suid);
            if (existClientId != null) {
                FileUploadState existingState = redisStateManager.getState(existClientId);
                if (existingState != null && existingState.getFileSize() == fileSize) {
                    try {
                        support.validateUploadOwnership(userId, existingState, existClientId);
                    } catch (GeneralException ex) {
                        log.warn("发现旧会话但所有权不匹配，忽略恢复: 旧客户端ID={}, 文件客户端键={}, tenantId={}",
                                existClientId, fileClientKey, tenantId);
                        existingState = null;
                    }
                }
                if (existingState != null && existingState.getFileSize() == fileSize
                        && support.isSessionTargetMatched(existingState, targetFileId)) {
                    support.rejectUnsupportedRecoverySchema(existingState);
                    log.info("发现可恢复的上传会话: 客户端ID={}, 文件客户端键={}", existClientId, fileClientKey);
                    redisStateManager.removePausedSession(existClientId);
                    redisStateManager.updateLastActivityTime(existClientId);
                    return createResumeDto(existingState);
                } else {
                    if (existingState != null && existingState.getFileSize() == fileSize
                            && !support.isSessionTargetMatched(existingState, targetFileId)) {
                        log.info("发现旧会话但目标文件不匹配，跳过恢复: 旧客户端ID={}, 文件客户端键={}",
                                existClientId, fileClientKey);
                    } else {
                        log.warn("发现旧会话但无法恢复 (状态丢失或文件大小不匹配): 旧客户端ID={}, 文件客户端键={}",
                                existClientId, fileClientKey);
                    }
                    if (existingState != null && existingState.getFileSize() != fileSize) {
                        cleanupRecoveryService.cleanupUploadSessionInternal(suid, existClientId);
                    }
                }
            }
            clientId = UidEncoder.encodeCid(suid);
        }

        support.checkQuotaForNewUploadSession(tenantId, userId, fileSize, targetFileId);
        log.info("处理上传开始请求: 文件名={}, 文件大小={}, 内容类型={}, 用户SUID={}, 客户端ID={}",
                fileName, fileSize, normalizedContentType, suid, clientId);

        try {
            FileUploadState newState = new FileUploadState(
                    userId, fileName, fileSize, normalizedContentType, clientId, chunkSize, totalChunks, targetFileId
            );
            newState.setTenantId(tenantId);
            newState.setRecoverySchemaVersion(UploadSessionSupport.CURRENT_RECOVERY_SCHEMA_VERSION);
            initializeEncryptionState(newState, encryptionProperties);

            Path uploadDir = support.getUploadSessionDir(suid, clientId);
            Path processedDir = support.getProcessedSessionDir(suid, clientId);
            Files.createDirectories(uploadDir);
            Files.createDirectories(processedDir);

            newState.setSuid(suid);
            newState.setUploadTempPath(uploadDir.toString());
            newState.setProcessedTempPath(processedDir.toString());

            redisStateManager.saveNewState(newState, suid);
            log.info("创建新的上传会话: 客户端ID={}, 文件客户端键={}", clientId, fileClientKey);
            return createNewSessionDto(newState);
        } catch (IOException e) {
            log.error("创建上传会话或目录失败: 文件客户端键={}", fileClientKey, e);
            throw new GeneralException("创建上传会话失败: " + e.getMessage());
        }
    }

    /**
     * Handles one uploaded chunk from a client and schedules asynchronous chunk encryption.
     */
    public void uploadChunk(
            Long userId,
            String clientId,
            int chunkNumber,
            MultipartFile file,
            Executor fileProcessingExecutor
    ) {
        recordLegacyInvocation("uploadChunk", LegacyPathTelemetry.OUTCOME_ALLOWED);
        RLock finalizationLock = support.acquireUploadFinalizationLock(clientId);
        try {
            uploadChunkWithFinalizationLock(userId, clientId, chunkNumber, file, fileProcessingExecutor);
        } finally {
            support.releaseUploadFinalizationLock(finalizationLock, clientId);
        }
    }

    /**
     * Returns progress information for a legacy proxy upload session.
     */
    public ProgressVO getUploadProgress(Long userId, String clientId) {
        recordLegacyInvocation("getUploadProgress", LegacyPathTelemetry.OUTCOME_ALLOWED);
        FileUploadState state = redisStateManager.getState(clientId);
        if (state == null) {
            throw new GeneralException(ResultEnum.UPLOAD_SESSION_NOT_FOUND);
        }
        support.validateUploadOwnership(userId, state, clientId);

        redisStateManager.updateLastActivityTime(clientId);
        UploadSessionSupport.ProgressInfo progressInfo = support.calculateProgressInfo(state);
        boolean paused = redisStateManager.isSessionPaused(clientId);

        String status;
        if (UploadSessionSupport.UPLOAD_SESSION_STATUS_COMPLETED.equals(state.getStatus())) {
            status = UploadSessionSupport.UPLOAD_SESSION_STATUS_COMPLETED;
        } else if (paused) {
            status = "paused";
        } else if (progressInfo.totalChunks() > 0 && progressInfo.processedCount() == progressInfo.totalChunks()) {
            status = "completed";
        } else if (progressInfo.processedCount() > 0) {
            status = "processing";
        } else if (progressInfo.uploadedCount() > 0) {
            status = "uploading";
        } else {
            status = "pending";
        }

        ProgressVO responseDto = new ProgressVO(
                progressInfo.totalProgress(),
                progressInfo.uploadProgressPercent(),
                progressInfo.processProgressPercent(),
                progressInfo.uploadedCount(),
                progressInfo.processedCount(),
                progressInfo.totalChunks(),
                clientId,
                status
        );
        log.debug("获取进度成功: 客户端ID={}, 总进度={}%", clientId, progressInfo.totalProgress());
        return responseDto;
    }

    /**
     * Cancels a legacy proxy upload session and cleans up temporary resources.
     */
    public boolean cancelUpload(Long userId, String clientId) {
        recordLegacyInvocation("cancelUpload", LegacyPathTelemetry.OUTCOME_ALLOWED);
        String suid = UidEncoder.encodeUid(String.valueOf(userId));
        log.info("收到取消上传请求: 客户端ID={}", clientId);
        FileUploadState state = redisStateManager.getState(clientId);
        if (state == null) {
            return cleanupRecoveryService.cleanupUploadSessionInternal(suid, clientId);
        }
        support.validateUploadOwnership(userId, state, clientId);
        return cleanupRecoveryService.cleanupUploadSessionInternal(suid, clientId);
    }

    /**
     * Completes a legacy proxy upload session and dispatches synchronous storage attestation.
     */
    public void completeUpload(
            Long userId,
            String clientId,
            Executor fileProcessingExecutor,
            ApplicationEventPublisher eventPublisher,
            Object eventSource
    ) {
        recordLegacyInvocation("completeUpload", LegacyPathTelemetry.OUTCOME_ALLOWED);
        String suid = UidEncoder.encodeUid(String.valueOf(userId));

        FileUploadState state = redisStateManager.getState(clientId);
        if (state == null) {
            throw new GeneralException(ResultEnum.UPLOAD_SESSION_NOT_FOUND);
        }
        support.validateUploadOwnership(userId, state, clientId);
        support.rejectUnsupportedRecoverySchema(state);
        if (support.isUploadSessionCompleted(state)) {
            support.convergeCompletedSessionState(state, suid);
            log.info("上传会话已完成，忽略重复完成请求: 客户端ID={}, 文件名={}", clientId, state.getFileName());
            return;
        }

        RLock finalizationLock = support.acquireUploadFinalizationLock(clientId);
        try {
            completeUploadWithFinalizationLock(
                    userId, clientId, suid, state, fileProcessingExecutor, eventPublisher, eventSource);
        } finally {
            support.releaseUploadFinalizationLock(finalizationLock, clientId);
        }
    }

    /**
     * Pauses a legacy proxy upload session.
     */
    public void pauseUpload(Long userId, String clientId) {
        recordLegacyInvocation("pauseUpload", LegacyPathTelemetry.OUTCOME_ALLOWED);
        FileUploadState expectedState = redisStateManager.getState(clientId);
        if (expectedState == null) {
            throw new GeneralException(ResultEnum.UPLOAD_SESSION_NOT_FOUND);
        }

        support.validateUploadOwnership(userId, expectedState, clientId);
        support.rejectUnsupportedRecoverySchema(expectedState);

        RLock finalizationLock = support.acquireUploadFinalizationLock(clientId);
        try {
            FileUploadState latestState = support.requireLatestUploadState(
                    userId, clientId, expectedState);
            rejectTerminalUploadPause(latestState);
            FileUploadRedisStateManager.PauseTransitionResult pauseResult =
                    redisStateManager.addPausedSession(clientId);
            if (pauseResult == FileUploadRedisStateManager.PauseTransitionResult.SESSION_NOT_FOUND) {
                throw new GeneralException(ResultEnum.UPLOAD_SESSION_NOT_FOUND);
            }
            if (pauseResult == FileUploadRedisStateManager.PauseTransitionResult.TERMINAL) {
                throw new GeneralException(ResultEnum.FILE_RECORD_ERROR,
                        "上传会话已进入终态，禁止暂停");
            }
            if (pauseResult != FileUploadRedisStateManager.PauseTransitionResult.PAUSED) {
                throw new IllegalStateException("暂停状态原子转换返回未知结果");
            }
            log.info("上传会话已暂停: 客户端ID={}", clientId);
        } finally {
            support.releaseUploadFinalizationLock(finalizationLock, clientId);
        }
    }

    /**
     * Resumes a paused legacy proxy upload session.
     */
    public ResumeUploadVO resumeUpload(Long userId, String clientId) {
        recordLegacyInvocation("resumeUpload", LegacyPathTelemetry.OUTCOME_ALLOWED);
        FileUploadState state = redisStateManager.getState(clientId);
        if (state == null) {
            throw new GeneralException(ResultEnum.UPLOAD_SESSION_NOT_FOUND);
        }

        support.validateUploadOwnership(userId, state, clientId);
        support.rejectUnsupportedRecoverySchema(state);

        boolean wasPaused = redisStateManager.removePausedSession(clientId);
        ResumeUploadVO responseDto = new ResumeUploadVO(
                new ArrayList<>(state.getProcessedChunks()),
                state.getTotalChunks()
        );
        log.info("上传会话已恢复 (之前是否暂停={}): 客户端ID={}", wasPaused, clientId);
        return responseDto;
    }

    /**
     * Returns detailed upload status for a legacy proxy upload session.
     */
    public FileUploadStatusVO checkFileStatus(Long userId, String clientId) {
        recordLegacyInvocation("checkFileStatus", LegacyPathTelemetry.OUTCOME_ALLOWED);
        FileUploadState state = redisStateManager.getState(clientId);
        if (state == null) {
            throw new GeneralException(ResultEnum.UPLOAD_SESSION_NOT_FOUND);
        }

        support.validateUploadOwnership(userId, state, clientId);
        support.rejectUnsupportedRecoverySchema(state);

        redisStateManager.updateLastActivityTime(clientId);
        boolean isPaused = redisStateManager.isSessionPaused(clientId);
        UploadSessionSupport.ProgressInfo progressInfo = support.calculateProgressInfo(state);
        String statusCode;

        if (isPaused) {
            statusCode = "PAUSED";
        } else if (progressInfo.processedCount() == progressInfo.totalChunks() && progressInfo.totalChunks() > 0) {
            statusCode = "PROCESSING_COMPLETE";
        } else {
            statusCode = "UPLOADING";
        }

        FileUploadStatusVO responseDto = new FileUploadStatusVO(
                state.getFileName(), state.getFileSize(), state.getClientId(),
                isPaused, statusCode, progressInfo.totalProgress(),
                new ArrayList<>(state.getProcessedChunks()),
                progressInfo.processedCount(), progressInfo.totalChunks()
        );
        log.debug("检查状态成功: 客户端ID={}, 状态={}, 进度={}%", clientId, statusCode, progressInfo.totalProgress());
        return responseDto;
    }

    /**
     * Initializes stable encryption metadata for a legacy proxy session.
     */
    public void initializeEncryptionState(FileUploadState state, EncryptionProperties encryptionProperties) {
        if (state == null) {
            throw new GeneralException(ResultEnum.FILE_UPLOAD_ERROR, "上传会话状态不能为空");
        }
        if (encryptionProperties == null) {
            applyLegacyV1EncryptionState(state);
            return;
        }
        String configuredFormat = encryptionProperties.getWriterFormat();
        String format = configuredFormat == null || configuredFormat.isBlank()
                ? UploadSessionSupport.FRAMED_WRITER_FORMAT
                : configuredFormat.trim().toLowerCase(Locale.ROOT);
        if (UploadSessionSupport.FRAMED_WRITER_FORMAT.equals(format)) {
            int framePlainSize = encryptionProperties.getFramePlainSize();
            if (framePlainSize < cn.flying.service.manifest.ChunkManifestEncryption.MIN_FRAME_PLAIN_SIZE
                    || framePlainSize > cn.flying.service.manifest.ChunkManifestEncryption.MAX_FRAME_PLAIN_SIZE) {
                throw new GeneralException(ResultEnum.PARAM_ERROR,
                        "framed v2 framePlainSize 超出有界范围");
            }
            byte[] fileDek = framedAeadWriter.generateFileDek();
            byte[] fileNonce = framedAeadWriter.generateFileNonce();
            state.setEncryptionRecoveryVersion(UploadSessionSupport.CURRENT_ENCRYPTION_RECOVERY_VERSION);
            state.setEncryptionFormatVersion(FramedAeadCrypto.FORMAT_VERSION);
            state.setEncryptionAlgorithmSuite(cn.flying.service.manifest.ChunkManifestEncryption.SUITE_FRAMED_V2);
            state.setFileDataKey(fileDek);
            state.setFileNonce(fileNonce);
            state.setFramePlainSize(framePlainSize);
            state.setKeyDerivation(cn.flying.service.manifest.ChunkManifestEncryption.DERIVATION_HKDF_SHA256);
            state.setNonceDerivation(cn.flying.service.manifest.ChunkManifestEncryption.DERIVATION_HKDF_SHA256);
            state.setAadSchema(cn.flying.service.manifest.ChunkManifestEncryption.AAD_SCHEMA_FRAMED_V2);
            state.setTagSize(FramedAeadCrypto.TAG_SIZE);
            return;
        }
        if (UploadSessionSupport.LEGACY_WRITER_FORMAT.equals(format) || "legacy".equals(format)) {
            applyLegacyV1EncryptionState(state);
            return;
        }
        throw new GeneralException(ResultEnum.PARAM_ERROR,
                "不支持的普通上传 writer-format: " + configuredFormat);
    }

    private void applyLegacyV1EncryptionState(FileUploadState state) {
        state.setEncryptionRecoveryVersion(1);
        state.setEncryptionFormatVersion(cn.flying.service.manifest.ChunkManifestEncryption.FORMAT_LEGACY_V1);
        state.setEncryptionAlgorithmSuite(null);
        state.setFileDataKey(null);
        state.setFileNonce(null);
        state.setFramePlainSize(null);
        state.setKeyDerivation(null);
        state.setNonceDerivation(null);
        state.setAadSchema(null);
        state.setTagSize(null);
    }

    /**
     * Publishes the synchronous file storage event and marks Redis session state completed on success.
     */
    public void publishFileStorageEventAndMarkCompleted(
            Long userId,
            String suid,
            FileUploadState state,
            List<File> processedFiles,
            List<String> fileHashes,
            ApplicationEventPublisher eventPublisher,
            Object eventSource
    ) {
        try {
            eventPublisher.publishEvent(new FileStorageEvent(
                    eventSource != null ? eventSource : this,
                    state.getTenantId(),
                    userId,
                    state.getPreparedFileId(),
                    state.getFileName(),
                    suid,
                    state.getClientId(),
                    processedFiles,
                    fileHashes,
                    support.generateFileParam(state)
            ));
        } catch (RuntimeException storageError) {
            cleanupFailedLegacyFinalization(userId, state, suid);
            throw storageError;
        }
        log.info("文件存证事件已同步完成: 用户={}, 文件名={}, 分片数量={}",
                userId, state.getFileName(), processedFiles.size());

        try {
            support.cleanupLegacyTemporaryFilesStrict(state);
            redisStateManager.markCompleted(state.getClientId(), suid, 300);
            log.info("上传完成，已标记Redis状态为completed: 客户端ID={}", state.getClientId());
        } catch (IOException | RuntimeException completionStateError) {
            log.warn("标记Redis状态为completed失败，保留 DB SUCCESS 并要求客户端安全重试: 客户端ID={}",
                    state.getClientId(), completionStateError);
            throw new RetryableException(ResultEnum.SERVICE_UNAVAILABLE, completionStateError);
        }
    }

    /**
     * Streams the original SHA-256 across ordered raw chunks or reuses the persisted checkpoint.
     */
    public String resolveOriginalContentHash(String suid, FileUploadState state) {
        if (CommonUtils.isNotEmpty(state.getContentHash())) {
            return support.requireContentHash(state.getContentHash());
        }
        try {
            MessageDigest digest = MessageDigest.getInstance(UploadSessionSupport.HASH_ALGORITHM);
            byte[] buffer = new byte[8192];
            long totalBytes = 0L;
            for (int index = 0; index < state.getTotalChunks(); index++) {
                Path chunkPath = support.getChunkUploadPath(suid, state.getClientId(), index);
                if (!Files.isRegularFile(chunkPath)) {
                    throw new GeneralException(ResultEnum.FILE_UPLOAD_ERROR,
                            "原始分片缺失，无法生成内容哈希: " + index);
                }
                try (InputStream inputStream = Files.newInputStream(chunkPath)) {
                    int read;
                    while ((read = inputStream.read(buffer)) != -1) {
                        digest.update(buffer, 0, read);
                        totalBytes = Math.addExact(totalBytes, read);
                    }
                }
            }
            if (totalBytes != state.getFileSize()) {
                throw new GeneralException(ResultEnum.FILE_UPLOAD_ERROR, "原始分片总长度与文件大小不一致");
            }
            return UploadSessionSupport.CONTENT_HASH_PREFIX + java.util.HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 摘要算法不可用", e);
        } catch (IOException | ArithmeticException e) {
            throw new GeneralException(ResultEnum.FILE_UPLOAD_ERROR, "计算原文件内容哈希失败");
        }
    }

    /**
     * Processes one uploaded chunk inside session-state and per-chunk Redisson locks.
     */
    public void processChunkWithSessionAndChunkLocks(
            FileUploadState expectedState,
            FileUploadState latestState,
            int chunkNumber,
            Path chunkPath,
            Path processedChunkPath,
            Path taskTempPath,
            String queuedHash
    ) {
        String clientId = latestState.getClientId();
        if (!support.hasSameUploadPlan(expectedState, latestState, clientId)) {
            throw new GeneralException(ResultEnum.FILE_UPLOAD_ERROR, "异步处理期间上传计划发生变化");
        }
        if (support.isUploadSessionCompleted(latestState) || support.isManualReconciliationState(latestState)) {
            throw new GeneralException(ResultEnum.FILE_UPLOAD_ERROR, "上传会话已进入不可处理终态");
        }
        if (latestState.getProcessedChunks().contains(chunkNumber)) {
            validateProcessedChunkEvidence(latestState, chunkNumber, processedChunkPath);
            return;
        }

        String trustedHash = latestState.getChunkHashes().get("chunk_" + chunkNumber);
        if (CommonUtils.isEmpty(trustedHash) || !Objects.equals(trustedHash, queuedHash)) {
            throw new GeneralException(ResultEnum.FILE_UPLOAD_ERROR, "异步分片哈希检查点不一致");
        }
        try {
            if (!Files.isRegularFile(chunkPath)
                    || !Objects.equals(trustedHash, support.calculateChunkHashBase64(chunkPath))) {
                throw new GeneralException(ResultEnum.FILE_UPLOAD_ERROR, "原始分片与 Redis 哈希证据不一致");
            }

            byte[] stableKeyBytes = null;
            Files.createDirectories(processedChunkPath.getParent());
            if (support.isFramedV2(latestState)) {
                byte[] fileDek = latestState.getFileDataKey();
                byte[] fileNonce = latestState.getFileNonce();
                Integer framePlainSize = latestState.getFramePlainSize();
                if (fileDek == null || fileNonce == null || framePlainSize == null) {
                    throw new GeneralException(ResultEnum.FILE_RECORD_ERROR,
                            "framed v2 上传检查点不完整");
                }
                FramedAeadWriter.WriteResult result = framedAeadWriter.write(
                        chunkPath,
                        taskTempPath,
                        fileDek,
                        fileNonce,
                        chunkNumber,
                        latestState.getTotalChunks(),
                        framePlainSize);
                long expectedPlainSize = support.expectedChunkSize(latestState, chunkNumber);
                if (result.plainSize() != expectedPlainSize
                        || !Objects.equals(
                        result.plainHash(), support.canonicalSha256FromBase64Url(trustedHash))) {
                    throw new GeneralException(ResultEnum.FILE_UPLOAD_ERROR,
                            "framed v2 分片明文证据不一致");
                }
            } else {
                ChunkEncryptionStrategy strategy = encryptionStrategyFactory.getStrategy();
                SecretKey candidateKey = strategy.generateKey();
                stableKeyBytes = redisStateManager.getOrCreateChunkKey(
                        clientId, chunkNumber, candidateKey.getEncoded());
                SecretKey stableKey = new SecretKeySpec(
                        stableKeyBytes, resolveSecretKeyAlgorithm(strategy));
                byte[] iv = strategy.generateIv();
                EncryptionContext encryptionContext = strategy.createEncryptionContext(stableKey, iv);

                try (InputStream input = Files.newInputStream(chunkPath);
                     FileChannel tempChannel = FileChannel.open(
                             taskTempPath, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
                     OutputStream output = Channels.newOutputStream(tempChannel)) {
                    output.write(ChunkFileHeader.createHeader(strategy));
                    output.write(iv);
                    byte[] buffer = new byte[UploadSessionSupport.BUFFER_SIZE];
                    int bytesRead;
                    while ((bytesRead = input.read(buffer)) != -1) {
                        byte[] encryptedBytes = strategy.encryptUpdate(
                                encryptionContext, buffer, 0, bytesRead);
                        if (encryptedBytes.length > 0) {
                            output.write(encryptedBytes);
                        }
                    }
                    byte[] finalBytes = strategy.encryptFinal(encryptionContext);
                    if (finalBytes.length > 0) {
                        output.write(finalBytes);
                    }
                    output.write(UploadSessionSupport.HASH_SEPARATOR.getBytes(StandardCharsets.UTF_8));
                    output.write(trustedHash.getBytes(StandardCharsets.UTF_8));
                    output.flush();
                    tempChannel.force(true);
                }
            }

            Files.move(
                    taskTempPath,
                    processedChunkPath,
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
            if (!Files.isRegularFile(processedChunkPath)) {
                throw new IOException("原子发布后的处理分片不存在");
            }
            if (!support.isFramedV2(latestState)) {
                if (stableKeyBytes == null || stableKeyBytes.length == 0) {
                    throw new GeneralException(ResultEnum.FILE_RECORD_ERROR,
                            "legacy 分片稳定密钥缺失");
                }
                latestState.getKeys().put(chunkNumber, stableKeyBytes);
            }
            redisStateManager.addProcessedChunk(clientId, chunkNumber);
            FileUploadState updatedState = redisStateManager.getState(clientId);
            if (updatedState != null) {
                support.updateUploadProgress(updatedState, "处理完分片 " + chunkNumber);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("异步分片文件处理失败", e);
        }
    }

    /**
     * Completes legacy v1 circular key chaining or re-authenticates v2 framed chunks prior to storage.
     */
    public void completeFileProcessing(String suid, FileUploadState state) throws IOException {
        if (support.isFramedV2(state)) {
            verifyFramedProcessedChunks(suid, state);
            return;
        }
        log.info("------------开始最终处理步骤 (追加下一个分片密钥): 客户端ID={}--------------", state.getClientId());
        int totalChunks = state.getTotalChunks();
        Map<Integer, byte[]> keys = redisStateManager.getChunkKeys(state.getClientId());

        if (keys == null) {
            log.error("获取分片密钥失败: keys 为 null, 客户端ID={}. 无法完成处理。", state.getClientId());
            throw new IOException("无法完成处理：无法获取分片密钥信息。");
        }

        if (keys.size() < totalChunks) {
            log.error("密钥数量 ({}) 少于分片总数 ({}), 客户端ID={}. 无法完成处理。", keys.size(), totalChunks, state.getClientId());
            throw new IOException("无法完成处理：并非所有分片的密钥都可用。");
        }
        for (int i = 0; i < totalChunks; i++) {
            if (keys.get(i) == null) {
                log.error("分片 {} 的密钥丢失 (为 null), 客户端ID={}. 无法完成处理。", i, state.getClientId());
                throw new IOException("无法完成处理：分片 " + i + " 的密钥丢失。");
            }
        }

        for (int i = 0; i < totalChunks - 1; i++) {
            Path currentChunkPath = support.getChunkProcessedPath(suid, state.getClientId(), i);
            byte[] nextChunkKey = keys.get(i + 1);
            appendKeyToFile(
                    currentChunkPath,
                    nextChunkKey,
                    requirePlainChunkHash(state, i),
                    i);
        }

        if (totalChunks > 0) {
            int lastChunkIndex = totalChunks - 1;
            Path lastChunkPath = support.getChunkProcessedPath(suid, state.getClientId(), lastChunkIndex);
            byte[] firstChunkKey = keys.get(0);
            appendKeyToFile(
                    lastChunkPath,
                    firstChunkKey,
                    requirePlainChunkHash(state, lastChunkIndex),
                    lastChunkIndex);
        }

        log.info("最终处理步骤 (追加下一个分片密钥) 完成: 客户端ID={}", state.getClientId());
    }

    /**
     * Atomically appends the next chunk key to an encrypted legacy chunk file.
     */
    public void appendKeyToFile(
            Path filePath,
            byte[] keyBytes,
            String expectedPlainHash,
            int chunkIndex
    ) throws IOException {
        if (!Files.isRegularFile(filePath)) {
            log.error("处理后的分片文件未找到，无法追加密钥: {}", filePath);
            throw new FileNotFoundException("处理后的分片文件未找到: " + filePath.getFileName());
        }
        if (keyBytes == null || keyBytes.length == 0) {
            throw new IOException("分片 " + chunkIndex + " 的下一个密钥为空");
        }
        if (hasExactNextKeyMetadata(filePath, expectedPlainHash, keyBytes)) {
            log.info("分片 {} 已存在相同 NEXT_KEY 元数据，跳过重复发布: {}", chunkIndex, filePath);
            return;
        }

        Path tempPath = filePath.resolveSibling(
                filePath.getFileName() + ".next-key-" + UUID.randomUUID() + ".tmp");
        byte[] metadata = (UploadSessionSupport.KEY_SEPARATOR + Base64.getEncoder().encodeToString(keyBytes))
                .getBytes(StandardCharsets.UTF_8);
        try {
            try (InputStream input = Files.newInputStream(filePath, StandardOpenOption.READ);
                 FileChannel tempChannel = FileChannel.open(
                         tempPath, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
                 OutputStream output = Channels.newOutputStream(tempChannel)) {
                input.transferTo(output);
                output.write(metadata);
                output.flush();
                tempChannel.force(true);
            }
            Files.move(
                    tempPath,
                    filePath,
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
            log.debug("已原子发布分片 {} 的下一个密钥", chunkIndex);
        } catch (IOException publishError) {
            log.error("原子发布分片 {} 的下一个密钥失败: 路径={}",
                    chunkIndex, filePath, publishError);
            throw new IOException("追加密钥到分片 " + chunkIndex + " 失败", publishError);
        } finally {
            support.tryDelete(tempPath);
        }
    }

    private void ensureLegacyProxyEnabled(String operation) {
        if (!isLegacyProxyEnabled()) {
            recordLegacyInvocation(operation, LegacyPathTelemetry.OUTCOME_DISABLED);
            throw new GeneralException(
                    ResultEnum.FILE_UPLOAD_ERROR,
                    "后端代理分片上传已停用，请使用直传接口");
        }
        recordLegacyInvocation(operation, LegacyPathTelemetry.OUTCOME_ALLOWED);
    }

    private void recordLegacyInvocation(String operation, String outcome) {
        LegacyPathTelemetry.record(
                directMeterRegistry,
                meterRegistryProvider,
                LegacyPathTelemetry.PATH_LEGACY_CHUNK_PROXY_UPLOAD,
                operation,
                outcome);
    }

    private void uploadChunkWithFinalizationLock(
            Long userId,
            String clientId,
            int chunkNumber,
            MultipartFile file,
            Executor fileProcessingExecutor
    ) {
        String suid = UidEncoder.encodeUid(String.valueOf(userId));

        FileUploadState state = redisStateManager.getState(clientId);
        if (state == null) {
            throw new GeneralException(ResultEnum.UPLOAD_SESSION_NOT_FOUND);
        }

        support.validateUploadOwnership(userId, state, clientId);
        support.rejectUnsupportedRecoverySchema(state);

        if (redisStateManager.isSessionPaused(clientId)) {
            throw new GeneralException("上传已暂停，请先恢复上传: 客户端ID=" + clientId);
        }

        redisStateManager.updateLastActivityTime(clientId);

        if (!support.isValidChunkNumber(chunkNumber, state.getTotalChunks())) {
            throw new GeneralException("无效的分片序号: 序号=" + chunkNumber + ", 总数=" + state.getTotalChunks());
        }
        if (file.isEmpty()) {
            throw new GeneralException("上传的分片不能为空: 客户端ID=" + clientId + ", 序号=" + chunkNumber);
        }
        validateUploadedChunkSize(state, chunkNumber, file.getSize());

        Path chunkPath = support.getChunkUploadPath(suid, clientId, chunkNumber);
        Path rawTaskPath = chunkPath.resolveSibling(
                chunkPath.getFileName() + "." + UUID.randomUUID() + ".uploading");
        String calculatedHashBase64;
        boolean rawPublished = false;
        boolean uploadedEvidenceCommitted = false;

        try {
            if (state.getUploadedChunks().contains(chunkNumber)
                    || state.getProcessedChunks().contains(chunkNumber)) {
                String persistedHash = state.getChunkHashes().get("chunk_" + chunkNumber);
                String incomingHash = support.calculateMultipartHashBase64(file);
                if (CommonUtils.isEmpty(persistedHash)
                        || !Objects.equals(persistedHash, incomingHash)) {
                    throw new GeneralException(
                            ResultEnum.FILE_UPLOAD_ERROR,
                            "同一分片重复上传内容与既有哈希不一致");
                }
                if (state.getProcessedChunks().contains(chunkNumber)) {
                    validateProcessedChunkEvidence(
                            state,
                            chunkNumber,
                            support.getChunkProcessedPath(suid, clientId, chunkNumber));
                    log.info("分片 {} 已处理且证据完整，幂等返回: 客户端ID={}", chunkNumber, clientId);
                    return;
                }
                if (!Files.isRegularFile(chunkPath)) {
                    throw new GeneralException(
                            ResultEnum.FILE_UPLOAD_ERROR,
                            "已上传分片缺少可恢复的原始文件或哈希证据");
                }
                processChunkImmediately(suid, state, chunkNumber, chunkPath, persistedHash, fileProcessingExecutor);
                log.info("分片 {} 已上传但尚未处理，已幂等排队处理: 客户端ID={}", chunkNumber, clientId);
                return;
            }

            log.debug("开始保存分片: 路径={}", chunkPath);
            Files.createDirectories(chunkPath.getParent());

            MessageDigest digest = MessageDigest.getInstance(UploadSessionSupport.HASH_ALGORITHM);
            long bytesWritten;
            try (InputStream inputStream = file.getInputStream();
                 DigestInputStream digestInputStream = new DigestInputStream(inputStream, digest);
                 FileChannel rawChannel = FileChannel.open(
                         rawTaskPath, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
                 OutputStream outputStream = Channels.newOutputStream(rawChannel)) {

                bytesWritten = digestInputStream.transferTo(outputStream);
                outputStream.flush();
                rawChannel.force(true);
            }

            if (bytesWritten != file.getSize()) {
                log.warn("写入字节数 ({}) 与文件大小 ({}) 不符: 分片={}, 客户端ID={}",
                        bytesWritten, file.getSize(), chunkNumber, clientId);
                throw new GeneralException(ResultEnum.FILE_UPLOAD_ERROR);
            }

            byte[] hashBytes = digest.digest();
            calculatedHashBase64 = Base64.getUrlEncoder().withoutPadding().encodeToString(hashBytes);

            Files.move(
                    rawTaskPath,
                    chunkPath,
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
            rawPublished = true;

            log.info("分片 {} 保存成功: 客户端ID={}, 大小={}, 哈希={}", chunkNumber, clientId, bytesWritten, calculatedHashBase64);

            if (!redisStateManager.addUploadedChunkWithHash(clientId, chunkNumber, calculatedHashBase64)) {
                log.error("Redis 原子更新失败: 客户端ID={}, 分片={}", clientId, chunkNumber);
                throw new GeneralException("更新上传状态失败");
            }
            uploadedEvidenceCommitted = true;

            processChunkImmediately(suid, state, chunkNumber, chunkPath, calculatedHashBase64, fileProcessingExecutor);
            support.updateUploadProgress(state, "上传分片 " + chunkNumber);
        } catch (NoSuchAlgorithmException e) {
            log.error("哈希算法 {} 不可用!", UploadSessionSupport.HASH_ALGORITHM, e);
            support.tryDelete(rawTaskPath);
            cleanupRawChunkOnlyWhenEvidenceAbsent(
                    clientId, chunkNumber, chunkPath, rawPublished, uploadedEvidenceCommitted);
            throw new GeneralException("内部服务器错误：哈希算法不可用");
        } catch (IOException e) {
            log.error("保存或哈希分片 {} 失败: 客户端ID={}", chunkNumber, state.getClientId(), e);
            support.tryDelete(rawTaskPath);
            cleanupRawChunkOnlyWhenEvidenceAbsent(
                    clientId, chunkNumber, chunkPath, rawPublished, uploadedEvidenceCommitted);
            throw new GeneralException("保存分片失败: " + e.getMessage());
        } catch (Exception e) {
            log.error("处理分片 {} 时发生未知错误: 客户端ID={}", chunkNumber, state.getClientId(), e);
            support.tryDelete(rawTaskPath);
            cleanupRawChunkOnlyWhenEvidenceAbsent(
                    clientId, chunkNumber, chunkPath, rawPublished, uploadedEvidenceCommitted);
            throw new RuntimeException("处理分片时发生未知错误: " + e.getMessage(), e);
        }
    }

    private void cleanupRawChunkOnlyWhenEvidenceAbsent(
            String clientId,
            int chunkNumber,
            Path chunkPath,
            boolean rawPublished,
            boolean evidenceCommitted
    ) {
        if (!rawPublished || evidenceCommitted) {
            return;
        }
        try {
            FileUploadState latestState = redisStateManager.getState(clientId);
            if (latestState != null
                    && (latestState.getUploadedChunks().contains(chunkNumber)
                    || latestState.getProcessedChunks().contains(chunkNumber)
                    || latestState.getChunkHashes().containsKey("chunk_" + chunkNumber))) {
                log.warn("上传证据写响应不确定但回读发现已提交，保留原始分片: clientId={}, chunk={}",
                        clientId, chunkNumber);
                return;
            }
            support.tryDelete(chunkPath);
        } catch (RuntimeException readError) {
            log.warn("无法确认上传证据是否提交，保留原始分片供重试: clientId={}, chunk={}",
                    clientId, chunkNumber, readError);
        }
    }

    private void validateUploadedChunkSize(FileUploadState state, int chunkNumber, long actualSize) {
        long expectedSize = support.expectedChunkSize(state, chunkNumber);
        if (expectedSize <= 0) {
            throw new GeneralException(ResultEnum.PARAM_ERROR, "分片计划无效");
        }
        if (actualSize != expectedSize) {
            throw new GeneralException(ResultEnum.PARAM_ERROR,
                    "分片大小与上传计划不匹配: 序号=" + chunkNumber
                            + ", 期望=" + expectedSize + ", 实际=" + actualSize);
        }
    }

    private void completeUploadWithFinalizationLock(
            Long userId,
            String clientId,
            String suid,
            FileUploadState expectedState,
            Executor fileProcessingExecutor,
            ApplicationEventPublisher eventPublisher,
            Object eventSource
    ) {
        FileUploadState state = support.requireLatestUploadState(userId, clientId, expectedState);
        support.rejectUnboundPreparedCheckpoint(state);
        if (support.isUploadSessionCompleted(state)) {
            support.convergeCompletedSessionState(state, suid);
            log.info("上传会话已被并发完成，忽略重复完成请求: 客户端ID={}", clientId);
            return;
        }
        if (support.recoverLegacySuccessFinalization(userId, suid, state)) {
            return;
        }

        log.info("处理完成上传请求: 客户端ID={}, 文件名={}", clientId, state.getFileName());
        redisStateManager.updateLastActivityTime(clientId);

        int expectedChunks = state.getTotalChunks();
        boolean allProcessed = state.getProcessedChunks().size() == expectedChunks;

        if (!allProcessed) {
            log.warn("请求完成上传时，并非所有分片都已处理: 客户端ID={}, 已处理={}, 总数={}",
                    clientId, state.getProcessedChunks().size(), expectedChunks);
            int requeuedChunks = requeueMissingProcessedChunks(suid, state, fileProcessingExecutor);
            throw new RetryableException(ResultEnum.SERVICE_UNAVAILABLE,
                    Map.of(
                            "processed", state.getProcessedChunks().size(),
                            "expected", expectedChunks,
                            "requeued", requeuedChunks));
        }

        state = support.requireLatestCompletionState(
                userId, clientId, state, expectedChunks);
        if (support.isUploadSessionCompleted(state)) {
            support.convergeCompletedSessionState(state, suid);
            log.info("上传会话已被并发完成，忽略重复完成请求: 客户端ID={}", clientId);
            return;
        }
        if (support.recoverLegacySuccessFinalization(userId, suid, state)) {
            return;
        }

        try {
            support.recheckQuotaBeforeFinalProcessing(userId, state);
            completeFileProcessing(suid, state);

            String contentHash = resolveOriginalContentHash(suid, state);
            state.setContentHash(contentHash);
            redisStateManager.updateState(state);

            Path uploadSessionDir = support.getUploadSessionDir(suid, clientId);
            support.cleanupDirectory(uploadSessionDir);
            log.info("原始上传分片目录已清理: {}", uploadSessionDir);

            state = support.reserveQuotaAndPrepareStoreFile(userId, state);
            log.info("文件上传和处理流程完成: 客户端ID={}, 文件名={}", clientId, state.getFileName());

            List<File> processedFiles = support.collectProcessedFiles(suid, clientId);
            if (processedFiles == null) {
                log.error("收集处理后的文件失败，无法继续存证流程: 客户端ID={}, 文件名={}", clientId, state.getFileName());
                cleanupFailedLegacyFinalization(userId, state, suid);
                throw new GeneralException("收集处理后的文件失败，文件存证中止");
            }

            List<String> fileHashes = support.collectCipherFileHashes(state, processedFiles);
            if (fileHashes == null) {
                log.error("收集文件哈希值失败，无法继续存证流程: 客户端ID={}, 文件名={}", clientId, state.getFileName());
                cleanupFailedLegacyFinalization(userId, state, suid);
                throw new GeneralException("收集文件哈希值失败，文件存证中止");
            }

            if (processedFiles.size() != fileHashes.size()) {
                log.error("处理后的文件数量({})与哈希值数量({})不匹配: 客户端ID={}, 文件名={}",
                        processedFiles.size(), fileHashes.size(), clientId, state.getFileName());
                cleanupFailedLegacyFinalization(userId, state, suid);
                throw new GeneralException("文件数量与哈希数量不匹配，文件存证中止");
            }

            log.info("成功收集文件和哈希值: 客户端ID={}, 文件名={}, 分片数量={}",
                    clientId, state.getFileName(), processedFiles.size());

            if (eventPublisher == null) {
                log.error("事件发布器未初始化，无法发送文件存证事件: 客户端ID={}, 文件名={}", clientId, state.getFileName());
                cleanupFailedLegacyFinalization(userId, state, suid);
                throw new GeneralException("事件发布器未初始化，文件存证中止");
            }
            publishFileStorageEventAndMarkCompleted(
                    userId, suid, state, processedFiles, fileHashes, eventPublisher, eventSource);
        } catch (IOException e) {
            log.error("完成文件处理或清理时失败: 客户端ID={}", clientId, e);
            throw new GeneralException("完成处理失败：" + e.getMessage());
        } catch (RetryableException e) {
            throw e;
        } catch (GeneralException e) {
            throw e;
        } catch (Exception e) {
            log.error("完成文件处理时发生未知错误: 客户端ID={}", clientId, e);
            throw new RuntimeException("完成处理时发生未知错误：" + e.getMessage(), e);
        }
    }

    private void cleanupFailedLegacyFinalization(
            Long userId,
            FileUploadState state,
            String suid
    ) {
        if (!support.markUploadTargetFailed(userId, state)) {
            return;
        }
        try {
            support.cleanupLegacyTemporaryFilesStrict(state);
        } catch (IOException | RuntimeException cleanupError) {
            log.warn("普通上传失败态已收敛但临时目录清理失败，保留 active/state 重试: clientId={}",
                    state.getClientId(), cleanupError);
            throw new RetryableException(ResultEnum.SERVICE_UNAVAILABLE, cleanupError);
        }
        redisStateManager.removeSession(state.getClientId(), suid);
    }

    private void rejectTerminalUploadPause(FileUploadState state) {
        if (support.isUploadSessionCompleted(state) || support.isManualReconciliationState(state)) {
            throw new GeneralException(ResultEnum.FILE_RECORD_ERROR,
                    "上传会话已进入终态，禁止暂停");
        }
    }

    private StartUploadVO createResumeDto(FileUploadState state) {
        return new StartUploadVO(state.getClientId(),
                state.getChunkSize(), state.getTotalChunks(), state.getTotalChunks() == 1,
                new ArrayList<>(state.getUploadedChunks()),
                new ArrayList<>(state.getProcessedChunks()),
                true
        );
    }

    private StartUploadVO createNewSessionDto(FileUploadState state) {
        return new StartUploadVO(
                state.getClientId(),
                state.getChunkSize(), state.getTotalChunks(), state.getTotalChunks() == 1,
                Collections.emptyList(),
                Collections.emptyList(),
                false
        );
    }

    private void processChunkImmediately(
            String suid,
            FileUploadState state,
            int chunkNumber,
            Path chunkPath,
            String chunkHashBase64,
            Executor fileProcessingExecutor
    ) {
        CompletableFuture.runAsync(() -> {
            String clientId = state.getClientId();
            Path processedChunkPath = support.getChunkProcessedPath(suid, clientId, chunkNumber);
            Path taskTempPath = processedChunkPath.resolveSibling(
                    processedChunkPath.getFileName() + ".tmp-" + UUID.randomUUID());
            RLock finalizationLock = null;
            RLock chunkLock = null;
            log.debug("-------------开始异步处理分片 {}: 原始路径={}, 加密算法={} -------------",
                    chunkNumber, chunkPath, encryptionStrategyFactory.getCurrentAlgorithmName());

            try {
                finalizationLock = support.acquireAsyncChunkFinalizationLock(clientId, chunkNumber);
                chunkLock = support.acquireChunkProcessingLock(clientId, chunkNumber);
                redisStateManager.executeWithSessionStateLock(clientId, latestState -> {
                    processChunkWithSessionAndChunkLocks(
                            state,
                            latestState,
                            chunkNumber,
                            chunkPath,
                            processedChunkPath,
                            taskTempPath,
                            chunkHashBase64);
                    return null;
                });
                log.info("分片 {} 处理成功: 客户端ID={}, 处理后路径={}, 算法={}",
                        chunkNumber, clientId, processedChunkPath,
                        encryptionStrategyFactory.getCurrentAlgorithmName());
            } catch (GeneralException e) {
                log.error("分片 {} 加密失败: 客户端ID={}, 算法={}", chunkNumber, clientId,
                        encryptionStrategyFactory.getCurrentAlgorithmName(), e);
            } catch (Exception e) {
                log.error("异步处理分片 {} 失败: 客户端ID={}", chunkNumber, clientId, e);
            } finally {
                support.tryDelete(taskTempPath);
                support.releaseChunkProcessingLock(chunkLock, clientId, chunkNumber);
                support.releaseUploadFinalizationLock(finalizationLock, clientId);
            }
        }, fileProcessingExecutor);
    }

    private int requeueMissingProcessedChunks(String suid, FileUploadState state, Executor fileProcessingExecutor) {
        int requeued = 0;
        for (int chunkNumber = 0; chunkNumber < state.getTotalChunks(); chunkNumber++) {
            if (state.getProcessedChunks().contains(chunkNumber)
                    || !state.getUploadedChunks().contains(chunkNumber)) {
                continue;
            }
            String chunkHash = state.getChunkHashes().get("chunk_" + chunkNumber);
            Path rawChunkPath = support.getChunkUploadPath(
                    suid, state.getClientId(), chunkNumber);
            try {
                if (CommonUtils.isEmpty(chunkHash)
                        || !Files.isRegularFile(rawChunkPath)
                        || !Objects.equals(chunkHash, support.calculateChunkHashBase64(rawChunkPath))) {
                    throw new GeneralException(
                            ResultEnum.FILE_RECORD_ERROR,
                            "未处理分片缺少可验证的 uploaded/hash/raw 恢复证据");
                }
            } catch (IOException rawReadError) {
                throw new GeneralException(
                        ResultEnum.FILE_RECORD_ERROR,
                        "读取未处理分片恢复证据失败");
            }
            processChunkImmediately(
                    suid, state, chunkNumber, rawChunkPath, chunkHash, fileProcessingExecutor);
            requeued++;
        }
        return requeued;
    }

    private void validateProcessedChunkEvidence(
            FileUploadState state,
            int chunkNumber,
            Path processedChunkPath
    ) {
        if (support.isFramedV2(state)) {
            if (!Files.isRegularFile(processedChunkPath)) {
                throw new GeneralException(ResultEnum.FILE_RECORD_ERROR, "framed v2 processed 证据缺失");
            }
            return;
        }
        byte[] stableKey = state.getKeys().get(chunkNumber);
        if (stableKey == null || stableKey.length == 0 || !Files.isRegularFile(processedChunkPath)) {
            throw new GeneralException(ResultEnum.FILE_RECORD_ERROR, "processed 证据缺少密钥或最终密文");
        }
    }

    private String resolveSecretKeyAlgorithm(ChunkEncryptionStrategy strategy) {
        return strategy.getAlgorithmName().toLowerCase(Locale.ROOT).contains("chacha")
                ? "ChaCha20"
                : "AES";
    }

    private void verifyFramedProcessedChunks(String suid, FileUploadState state) throws IOException {
        byte[] fileDek = state.getFileDataKey();
        byte[] fileNonce = state.getFileNonce();
        Integer framePlainSize = state.getFramePlainSize();
        if (fileDek == null || fileNonce == null || framePlainSize == null) {
            throw new IOException("framed v2 加密检查点不完整");
        }
        for (int index = 0; index < state.getTotalChunks(); index++) {
            Path processedPath = support.getChunkProcessedPath(suid, state.getClientId(), index);
            FramedAeadWriter.WriteResult result = framedAeadWriter.verify(
                    processedPath,
                    fileDek,
                    fileNonce,
                    index,
                    state.getTotalChunks(),
                    framePlainSize);
            long expectedPlainSize = support.expectedChunkSize(state, index);
            String expectedPlainHash = support.canonicalSha256FromBase64Url(
                    requirePlainChunkHash(state, index));
            if (result.plainSize() != expectedPlainSize
                    || !Objects.equals(result.plainHash(), expectedPlainHash)) {
                throw new IOException("framed v2 分片认证结果与上传证据不一致: " + index);
            }
        }
    }

    private String requirePlainChunkHash(FileUploadState state, int chunkIndex) throws IOException {
        String hash = state.getChunkHashes().get("chunk_" + chunkIndex);
        if (CommonUtils.isEmpty(hash)) {
            throw new IOException("分片 " + chunkIndex + " 缺少权威明文哈希");
        }
        return hash;
    }

    private boolean hasExactNextKeyMetadata(
            Path filePath,
            String expectedPlainHash,
            byte[] expectedKey
    ) throws IOException {
        byte[] plainHashSuffix = (UploadSessionSupport.HASH_SEPARATOR + expectedPlainHash)
                .getBytes(StandardCharsets.UTF_8);
        long fileSize = Files.size(filePath);
        int scanSize = (int) Math.min(fileSize, UploadSessionSupport.NEXT_KEY_TAIL_SCAN_BYTES);
        byte[] tailBytes = readFileTail(filePath, scanSize);
        int plainHashIndex = findLastBytesIndex(tailBytes, plainHashSuffix);
        if (plainHashIndex < 0) {
            throw new IOException("processed 文件缺少精确 plain hash 尾部证据");
        }
        int metadataStart = plainHashIndex + plainHashSuffix.length;
        if (metadataStart == tailBytes.length) {
            return false;
        }
        byte[] expectedMetadata = (UploadSessionSupport.KEY_SEPARATOR
                + Base64.getEncoder().encodeToString(expectedKey))
                .getBytes(StandardCharsets.UTF_8);
        byte[] actualMetadata = Arrays.copyOfRange(
                tailBytes, metadataStart, tailBytes.length);
        if (!Arrays.equals(expectedMetadata, actualMetadata)) {
            throw new IOException("processed 文件 NEXT_KEY 尾部不完整、重复或与预期密钥不一致");
        }
        return true;
    }

    private byte[] readFileTail(Path filePath, int length) throws IOException {
        long fileSize = Files.size(filePath);
        int resolvedLength = (int) Math.min(fileSize, Math.max(length, 0));
        byte[] result = new byte[resolvedLength];
        if (resolvedLength == 0) {
            return result;
        }

        try (InputStream inputStream = Files.newInputStream(filePath, StandardOpenOption.READ)) {
            long bytesToSkip = fileSize - resolvedLength;
            while (bytesToSkip > 0) {
                long skipped = inputStream.skip(bytesToSkip);
                if (skipped <= 0) {
                    throw new EOFException("无法定位到文件尾部指定位置");
                }
                bytesToSkip -= skipped;
            }

            int offset = 0;
            while (offset < resolvedLength) {
                int read = inputStream.read(result, offset, resolvedLength - offset);
                if (read < 0) {
                    throw new EOFException("读取文件尾部数据时提前结束");
                }
                offset += read;
            }
        }
        return result;
    }

    private int findLastBytesIndex(byte[] source, byte[] target) {
        if (source == null || target == null || source.length < target.length || target.length == 0) {
            return -1;
        }
        outer:
        for (int i = source.length - target.length; i >= 0; i--) {
            for (int j = 0; j < target.length; j++) {
                if (source[i + j] != target[j]) {
                    continue outer;
                }
            }
            return i;
        }
        return -1;
    }
}
