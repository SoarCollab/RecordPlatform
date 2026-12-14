package cn.flying.service.upload;

import cn.flying.api.utils.ResultUtils;
import cn.flying.common.constant.FileUploadStatus;
import cn.flying.common.constant.ResultEnum;
import cn.flying.common.exception.GeneralException;
import cn.flying.common.exception.RetryableException;
import cn.flying.common.tenant.TenantContext;
import cn.flying.common.util.CommonUtils;
import cn.flying.common.util.IdUtils;
import cn.flying.common.util.JsonConverter;
import cn.flying.dao.vo.file.FileUploadState;
import cn.flying.platformapi.request.AbortDirectMultipartUploadRequest;
import cn.flying.platformapi.request.DirectMultipartCompletedPart;
import cn.flying.service.FileService;
import cn.flying.service.QuotaService;
import cn.flying.service.assistant.FileUploadRedisStateManager;
import cn.flying.service.encryption.FramedAeadCrypto;
import cn.flying.service.manifest.ChunkManifestCanonicalizer;
import cn.flying.service.manifest.ChunkManifestEncryption;
import cn.flying.service.manifest.ChunkManifestView;
import cn.flying.service.manifest.FramedManifestFinalizationService;
import cn.flying.service.remote.FileRemoteClient;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.stereotype.Component;
import org.springframework.web.multipart.MultipartFile;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Shared Redis state locking, validation, filesystem, quota, and recovery helpers
 * used across upload session collaborators.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class UploadSessionSupport {

    public static final String UPLOAD_BASE_DIR = "uploads";
    public static final String PROCESSED_BASE_DIR = "processed";
    public static final int BUFFER_SIZE = 8 * 1024 * 1024;
    public static final long MAX_FILE_SIZE_BYTES = 4096 * 1024 * 1024L;
    public static final int MAX_CHUNK_SIZE_BYTES = 80 * 1024 * 1024;
    public static final int MAX_TOTAL_CHUNKS = 10_000;
    public static final int PROGRESS_UPDATE_INTERVAL_MS = 1000;
    public static final Pattern SAFE_FILENAME_PATTERN =
            Pattern.compile("^[\\p{IsHan}a-zA-Z0-9\\u4e00-\\u9fa5._\\-\\s,;!@#$%&()+=]+$");
    public static final Pattern DIRECT_SHA256_PATTERN = Pattern.compile("^sha256:[0-9a-f]{64}$");
    public static final Pattern DIRECT_STORAGE_NODE_PATTERN = Pattern.compile("^[A-Za-z0-9._-]{1,128}$");
    public static final String HASH_ALGORITHM = "SHA-256";
    public static final String CONTENT_HASH_PREFIX = "sha256:";
    public static final String HASH_SEPARATOR = "\n--HASH--\n";
    public static final String KEY_SEPARATOR = "\n--NEXT_KEY--\n";
    public static final int NEXT_KEY_TAIL_SCAN_BYTES = 512;

    public static final String UPLOAD_FINALIZATION_LOCK_KEY_PREFIX =
            "distributed:lock:upload:finalize:session:";
    public static final String PREPARED_FILE_FINALIZATION_LOCK_KEY_PREFIX =
            "distributed:lock:upload:finalize:prepared-file:";
    public static final String CHUNK_PROCESSING_LOCK_KEY_PREFIX =
            "distributed:lock:upload:process:chunk:";
    public static final long ASYNC_FINALIZATION_LOCK_WAIT_SECONDS = 5L;
    public static final int MAX_ASYNC_FINALIZATION_LOCK_ATTEMPTS = 6;
    public static final long ASYNC_FINALIZATION_LOCK_RETRY_BACKOFF_MILLIS = 50L;
    public static final long PREPARED_FILE_FINALIZATION_LOCK_WAIT_SECONDS = 5L;
    public static final String QUOTA_COMPLETE_LOCK_KEY_PREFIX =
            "distributed:lock:upload:quota:complete:tenant:";
    public static final long QUOTA_COMPLETE_LOCK_WAIT_SECONDS = 5L;

    public static final int MAX_CLEANUP_RETRIES = 3;
    public static final int CURRENT_RECOVERY_SCHEMA_VERSION = 1;
    public static final int CURRENT_ENCRYPTION_RECOVERY_VERSION = 2;
    public static final String FRAMED_WRITER_FORMAT = "v2";
    public static final String LEGACY_WRITER_FORMAT = "v1";
    public static final String FRAMED_ENCRYPTION_ALGORITHM = "FRAMED_AEAD_V2";

    public static final String UPLOAD_SESSION_STATUS_CLEANUP_MANUAL_REQUIRED =
            "cleanup_manual_required";
    public static final String UPLOAD_SESSION_STATUS_FINALIZATION_RECOVERY_PENDING =
            "finalization_recovery_pending";
    public static final String UPLOAD_SESSION_STATUS_FINALIZATION_MANUAL_REQUIRED =
            "finalization_manual_reconciliation_required";
    public static final long MANUAL_RECONCILIATION_TTL_SECONDS = 7 * 24 * 60 * 60L;
    public static final String UPLOAD_SESSION_STATUS_COMPLETED = "completed";

    public static final String DIRECT_STAGE_SESSION_CREATED = "SESSION_CREATED";
    public static final String DIRECT_STAGE_STORAGE_COMPLETED = "STORAGE_COMPLETED";
    public static final String DIRECT_STAGE_PREPARE_ID_ALLOCATED = "PREPARE_ID_ALLOCATED";
    public static final String DIRECT_STAGE_PREPARE_STORED = "PREPARE_STORED";
    public static final String DIRECT_STAGE_CHAIN_ATTESTING = "CHAIN_ATTESTING";
    public static final String DIRECT_STAGE_CHAIN_ATTESTED = "CHAIN_ATTESTED";
    public static final String DIRECT_STAGE_FILE_STORED = "FILE_STORED";
    public static final String DIRECT_STAGE_MANIFEST_STORED = "MANIFEST_STORED";

    private final FileUploadRedisStateManager redisStateManager;
    private final FileService fileService;
    private final QuotaService quotaService;
    private final RedissonClient redissonClient;
    private final FileRemoteClient fileRemoteClient;
    private final FramedManifestFinalizationService framedManifestFinalizationService;

    private volatile Path uploadBaseDir = Paths.get(UPLOAD_BASE_DIR);
    private volatile Path processedBaseDir = Paths.get(PROCESSED_BASE_DIR);

    /**
     * Overrides the upload and processed root directories (primarily for isolated filesystem tests).
     */
    public void setBaseDirectories(Path uploadBaseDir, Path processedBaseDir) {
        this.uploadBaseDir = Objects.requireNonNull(uploadBaseDir, "uploadBaseDir must not be null");
        this.processedBaseDir = Objects.requireNonNull(processedBaseDir, "processedBaseDir must not be null");
    }

    /**
     * Represents the convergence decision for a durable database target prior to session deletion.
     */
    public enum CleanupDatabaseDecision {
        ALLOW_DELETE,
        RECOVERED,
        RETAIN
    }

    /**
     * Captures upload and processing progress percentages derived from session state.
     */
    public record ProgressInfo(
            int totalChunks,
            int uploadedCount,
            int processedCount,
            int uploadProgressPercent,
            int processProgressPercent,
            int totalProgress
    ) {
    }

    /**
     * Aborts session-scoped direct-upload staging objects and verifies the remote result.
     */
    public void abortDirectUploadStorage(String clientId, FileUploadState state) {
        Long tenantId = state == null ? null : state.getTenantId();
        if (tenantId == null || tenantId < 0) {
            throw new GeneralException(ResultEnum.FILE_RECORD_ERROR, "直传会话 tenantId 无效，禁止清理 staging");
        }
        Boolean aborted = TenantContext.callWithTenantIsolation(
                tenantId,
                () -> ResultUtils.getData(fileRemoteClient.abortDirectMultipartUpload(
                        new AbortDirectMultipartUploadRequest(clientId, buildStorageAbortParts(state))
                )));
        if (!Boolean.TRUE.equals(aborted)) {
            throw new GeneralException(ResultEnum.FILE_SERVICE_ERROR, "直传 staging 清理失败");
        }
    }

    /**
     * Builds storage abort metadata from trusted Redis state.
     */
    public List<DirectMultipartCompletedPart> buildStorageAbortParts(FileUploadState state) {
        return state.getDirectUploadParts().stream()
                .map(part -> toStorageCompletedPart(part, null))
                .toList();
    }

    /**
     * Converts one direct-upload part state into storage completion/abort metadata.
     */
    public DirectMultipartCompletedPart toStorageCompletedPart(
            FileUploadState.DirectUploadPartState part,
            String eTag
    ) {
        return new DirectMultipartCompletedPart(
                part.getIndex(),
                part.getStagingObjectName(),
                part.getFinalObjectName(),
                part.getNodeName(),
                part.getStoragePath(),
                part.getSize(),
                eTag,
                part.getPlainHash(),
                part.getCipherHash(),
                normalizeChecksumAlgorithm(part.getChecksumAlgorithm())
        );
    }

    /**
     * Clears scheduling indexes only when re-reading confirms the primary session state is missing.
     */
    public void clearCleanupIndexesOnlyWhenMainStateMissing(String clientId) {
        try {
            if (redisStateManager.getState(clientId) == null) {
                redisStateManager.clearSessionIndexes(clientId);
            }
        } catch (RuntimeException stateReadError) {
            log.warn("清理会话 {} 时无法确认主状态是否缺失，保留全部 Redis 证据。",
                    clientId, stateReadError);
        }
    }

    /**
     * Increments cleanup failure count and moves exhausted sessions to bounded manual reconciliation.
     */
    public void recordCleanupFailure(
            FileUploadState state,
            int retryCount,
            Exception cleanupError
    ) {
        int persistedRetryCount = state.getCleanupRetryCount() == null
                ? retryCount
                : state.getCleanupRetryCount();
        int nextRetryCount = Math.min(MAX_CLEANUP_RETRIES, persistedRetryCount + 1);
        state.setCleanupRetryCount(nextRetryCount);
        if (nextRetryCount >= MAX_CLEANUP_RETRIES) {
            retainCleanupForManualReconciliation(state, cleanupError.getMessage());
            return;
        }
        redisStateManager.updateState(state);
        log.error("上传会话 {} 清理失败，将保留 Redis 状态以便重试: attempt={}/{}, reason={}",
                state.getClientId(), nextRetryCount, MAX_CLEANUP_RETRIES, cleanupError.getMessage());
    }

    /**
     * Retains cleanup state for manual reconciliation for 7 days without removing the recovery entry.
     */
    public void retainCleanupForManualReconciliation(FileUploadState state, String reason) {
        redisStateManager.retainManualReconciliationState(
                state,
                UPLOAD_SESSION_STATUS_CLEANUP_MANUAL_REQUIRED,
                MANUAL_RECONCILIATION_TTL_SECONDS);
        log.error("上传会话清理已转人工处理: clientId={}, reason={}", state.getClientId(), reason);
    }

    /**
     * Retains finalization state for manual reconciliation for 7 days.
     */
    public void retainFinalizationForManualReconciliation(FileUploadState state, String reason) {
        redisStateManager.retainManualReconciliationState(
                state,
                UPLOAD_SESSION_STATUS_FINALIZATION_MANUAL_REQUIRED,
                MANUAL_RECONCILIATION_TTL_SECONDS);
        log.error("上传最终化已转人工对账: clientId={}, preparedFileId={}, reason={}",
                state.getClientId(), state.getPreparedFileId(), reason);
    }

    /**
     * Returns true when a session has already entered manual cleanup or manual finalization state.
     */
    public boolean isManualReconciliationState(FileUploadState state) {
        return state != null
                && (UPLOAD_SESSION_STATUS_CLEANUP_MANUAL_REQUIRED.equals(state.getStatus())
                || UPLOAD_SESSION_STATUS_FINALIZATION_MANUAL_REQUIRED.equals(state.getStatus()));
    }

    /**
     * Resolves the normalized raw-upload session directory with path-traversal enforcement.
     */
    public Path getUploadSessionDir(String suid, String clientId) {
        Path base = uploadBaseDir.toAbsolutePath().normalize();
        Path resolved = base.resolve(suid).resolve(clientId).normalize();
        if (!resolved.startsWith(base)) {
            throw new GeneralException(ResultEnum.PARAM_IS_INVALID);
        }
        return resolved;
    }

    /**
     * Resolves a raw temporary directory string and verifies it stays strictly underneath the upload base directory.
     */
    public Path requireContainedUploadDirectory(String rawPath) throws IOException {
        return requireContainedSessionDirectory(rawPath, uploadBaseDir);
    }

    /**
     * Resolves a raw temporary directory string and verifies it stays strictly underneath the processed base directory.
     */
    public Path requireContainedProcessedDirectory(String rawPath) throws IOException {
        return requireContainedSessionDirectory(rawPath, processedBaseDir);
    }

    /**
     * Resolves a raw temporary directory string and verifies it stays strictly underneath {@code expectedBaseDir}.
     */
    public Path requireContainedSessionDirectory(String rawPath, String expectedBaseDir) throws IOException {
        if (CommonUtils.isEmpty(expectedBaseDir)) {
            throw new IOException("基础目录不能为空");
        }
        return requireContainedSessionDirectory(rawPath, Paths.get(expectedBaseDir));
    }

    /**
     * Resolves a raw temporary directory string and verifies it stays strictly underneath {@code expectedBaseDir}.
     */
    public Path requireContainedSessionDirectory(String rawPath, Path expectedBaseDir) throws IOException {
        if (CommonUtils.isEmpty(rawPath) || expectedBaseDir == null) {
            throw new IOException("临时目录或基础目录不能为空");
        }
        Path base = expectedBaseDir.toAbsolutePath().normalize();
        Path target = Paths.get(rawPath).toAbsolutePath().normalize();
        if (!target.startsWith(base) || target.equals(base)) {
            throw new IOException("拒绝访问越界临时目录: " + rawPath);
        }
        return target;
    }

    /**
     * Recursively deletes a directory and its contents.
     */
    public void cleanupDirectory(Path dirPath) throws IOException {
        List<Path> paths;
        try (Stream<Path> walk = Files.walk(dirPath)) {
            paths = walk.sorted(Comparator.reverseOrder()).toList();
        } catch (NoSuchFileException e) {
            log.debug("尝试清理目录，但目录不存在: {}", dirPath);
            return;
        }

        for (Path path : paths) {
            try {
                Files.delete(path);
            } catch (NoSuchFileException e) {
                log.debug("清理路径已被并发删除: {}", path);
            }
        }
        log.info("已清理目录: {}", dirPath);
    }

    /**
     * Resolves the normalized processed-chunk session directory with path-traversal enforcement.
     */
    public Path getProcessedSessionDir(String suid, String clientId) {
        Path base = processedBaseDir.toAbsolutePath().normalize();
        Path resolved = base.resolve(suid).resolve(clientId).normalize();
        if (!resolved.startsWith(base)) {
            throw new GeneralException(ResultEnum.PARAM_IS_INVALID);
        }
        return resolved;
    }

    /**
     * Best-effort file/directory deletion that logs warnings/errors instead of throwing.
     */
    public void tryDelete(Path path) {
        try {
            Files.delete(path);
        } catch (NoSuchFileException e) {
            // Ignore missing paths
        } catch (DirectoryNotEmptyException e) {
            log.warn("无法删除非空目录 (可能存在并发访问或延迟): {}", path);
        } catch (IOException e) {
            log.error("删除路径失败: {}", path, e);
        }
    }

    /**
     * Normalizes an arbitrary hash declaration into lowercase trimmed form.
     */
    public String normalizeDirectUploadHash(String value) {
        return value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
    }

    /**
     * Applies the canonical checksum algorithm default.
     */
    public String normalizeChecksumAlgorithm(String checksumAlgorithm) {
        if (CommonUtils.isEmpty(checksumAlgorithm)) {
            return ChunkManifestCanonicalizer.HASH_ALGORITHM;
        }
        String normalized = checksumAlgorithm.trim();
        return HASH_ALGORITHM.equalsIgnoreCase(normalized) ? HASH_ALGORITHM : normalized;
    }

    /**
     * Calculates the expected chunk size for a zero-based chunk index in direct upload.
     */
    public long expectedDirectChunkSize(long fileSize, int chunkSize, int index, int totalChunks) {
        if (index == totalChunks - 1) {
            return fileSize - ((long) chunkSize * index);
        }
        return chunkSize;
    }

    /**
     * Validates that an ETag consists solely of 1..255 visible ASCII characters.
     */
    public boolean isSafeDirectUploadEtag(String eTag) {
        if (eTag == null || eTag.length() < 1 || eTag.length() > 255) {
            return false;
        }
        for (int index = 0; index < eTag.length(); index++) {
            char value = eTag.charAt(index);
            if (value < 0x21 || value > 0x7E) {
                return false;
            }
        }
        return true;
    }

    /**
     * Validates a target version-upload file when {@code targetFileId} is bound to the upload session.
     */
    public void validateUploadTargetFile(Long userId, String fileName, long fileSize, Long targetFileId) {
        if (targetFileId == null) {
            return;
        }
        cn.flying.dao.dto.File targetFile = fileService.getById(targetFileId);
        if (targetFile == null) {
            throw new GeneralException(ResultEnum.FILE_NOT_EXIST);
        }
        if (!Objects.equals(targetFile.getUid(), userId)) {
            throw new GeneralException(ResultEnum.PERMISSION_UNAUTHORIZED);
        }
        if (!Objects.equals(targetFile.getStatus(), FileUploadStatus.PREPARE.getCode())) {
            throw new GeneralException(ResultEnum.VERSION_SOURCE_INVALID, "目标版本状态不允许上传");
        }
        if (!Objects.equals(targetFile.getFileName(), fileName)) {
            throw new GeneralException(ResultEnum.PARAM_ERROR, "上传文件名与目标版本不一致");
        }

        Long targetFileSize = targetFile.getFileSize();
        if (fileSize <= 0
                || targetFileSize == null
                || targetFileSize <= 0
                || targetFileSize.longValue() != fileSize) {
            throw new GeneralException(ResultEnum.PARAM_ERROR, "上传文件大小与目标版本不一致");
        }
    }

    /**
     * Validates that declared chunk count is within bounds and matches the file/chunk size plan.
     */
    public void validateUploadPlan(long fileSize, int chunkSize, int totalChunks) {
        if (totalChunks <= 0 || totalChunks > MAX_TOTAL_CHUNKS) {
            throw new GeneralException("分片总数必须在 1 到 " + MAX_TOTAL_CHUNKS + " 之间");
        }
        int expectedChunks = (int) ((fileSize + chunkSize - 1) / chunkSize);
        if (totalChunks != expectedChunks) {
            throw new GeneralException(ResultEnum.PARAM_ERROR, "分片总数与文件大小不匹配");
        }
    }

    /**
     * Computes expected byte size for chunk index from the persisted session state.
     */
    public long expectedChunkSize(FileUploadState state, int chunkNumber) {
        if (chunkNumber == state.getTotalChunks() - 1) {
            return state.getFileSize() - ((long) state.getChunkSize() * chunkNumber);
        }
        return state.getChunkSize();
    }

    /**
     * Returns true when the persisted target file ID matches the requested target.
     */
    public boolean isSessionTargetMatched(FileUploadState state, Long targetFileId) {
        return Objects.equals(state.getTargetFileId(), targetFileId);
    }

    /**
     * Marks the stable database file target as failed without batch-mutating by filename.
     */
    public boolean markUploadTargetFailed(Long userId, FileUploadState state) {
        if (state.getPreparedFileId() != null) {
            return fileService.markFileUploadFailed(userId, state.getPreparedFileId());
        }
        if (state.getTargetFileId() != null) {
            return fileService.markFileUploadFailed(userId, state.getTargetFileId());
        }
        return false;
    }

    /**
     * Strictly removes both temporary upload directories for legacy proxy sessions.
     */
    public void cleanupLegacyTemporaryFilesStrict(FileUploadState state) throws IOException {
        if (state == null
                || CommonUtils.isEmpty(state.getUploadTempPath())
                || CommonUtils.isEmpty(state.getProcessedTempPath())) {
            throw new IOException("上传会话缺少可验证的临时目录路径");
        }
        cleanupDirectory(requireContainedUploadDirectory(state.getUploadTempPath()));
        cleanupDirectory(requireContainedProcessedDirectory(state.getProcessedTempPath()));
    }

    /**
     * Returns true when the session uses framed AEAD v2 format.
     */
    public boolean isFramedV2(FileUploadState state) {
        return state != null
                && Objects.equals(state.getEncryptionFormatVersion(), FramedAeadCrypto.FORMAT_VERSION)
                && Objects.equals(state.getEncryptionAlgorithmSuite(), ChunkManifestEncryption.SUITE_FRAMED_V2);
    }

    /**
     * Acquires a non-blocking Redisson watchdog lock for session finalization.
     */
    public RLock acquireUploadFinalizationLock(String clientId) {
        RLock lock;
        try {
            lock = redissonClient.getLock(UPLOAD_FINALIZATION_LOCK_KEY_PREFIX + clientId);
            if (lock == null || !lock.tryLock()) {
                throw new RetryableException(
                        ResultEnum.SERVICE_UNAVAILABLE,
                        Map.of("reason", "upload finalization is already in progress"));
            }
        } catch (RetryableException e) {
            throw e;
        } catch (RuntimeException e) {
            log.warn("获取上传会话 finalizer 锁失败: clientId={}", clientId, e);
            throw new RetryableException(
                    ResultEnum.SERVICE_UNAVAILABLE,
                    Map.of("reason", "upload finalization lock is unavailable"));
        }
        return lock;
    }

    /**
     * Releases the session finalization lock directly without prior ownership polling.
     */
    public void releaseUploadFinalizationLock(RLock lock, String clientId) {
        if (lock == null) {
            return;
        }
        try {
            lock.unlock();
        } catch (IllegalMonitorStateException e) {
            log.debug("上传会话 finalizer 锁已不属于当前线程: clientId={}", clientId);
        } catch (RuntimeException e) {
            log.warn("释放上传会话 finalizer 锁失败: clientId={}", clientId, e);
        }
    }

    /**
     * Acquires a bounded-wait Redisson lock scoped to a prepared file ID.
     */
    public RLock acquirePreparedFileFinalizationLock(Long preparedFileId) {
        RLock lock;
        String lockKey = PREPARED_FILE_FINALIZATION_LOCK_KEY_PREFIX + preparedFileId;
        try {
            lock = redissonClient.getLock(lockKey);
            if (lock == null || !lock.tryLock(
                    PREPARED_FILE_FINALIZATION_LOCK_WAIT_SECONDS,
                    TimeUnit.SECONDS)) {
                throw new RetryableException(
                        ResultEnum.SERVICE_UNAVAILABLE,
                        Map.of("reason", "prepared file finalization is already in progress"));
            }
            return lock;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RetryableException(
                    ResultEnum.SERVICE_UNAVAILABLE,
                    Map.of("reason", "prepared file finalization lock wait was interrupted"));
        } catch (RetryableException e) {
            throw e;
        } catch (RuntimeException e) {
            log.warn("获取 PREPARE 文件最终化锁失败: lockKey={}", lockKey, e);
            throw new RetryableException(
                    ResultEnum.SERVICE_UNAVAILABLE,
                    Map.of("reason", "prepared file finalization lock is unavailable"));
        }
    }

    /**
     * Releases the prepared-file finalization lock.
     */
    public void releasePreparedFileFinalizationLock(RLock lock, Long preparedFileId) {
        if (lock == null) {
            return;
        }
        try {
            lock.unlock();
        } catch (IllegalMonitorStateException e) {
            log.debug("PREPARE 文件最终化锁已不属于当前线程: preparedFileId={}", preparedFileId);
        } catch (RuntimeException e) {
            log.warn("释放 PREPARE 文件最终化锁失败: preparedFileId={}", preparedFileId, e);
        }
    }

    /**
     * Acquires the bounded-wait tenant quota completion lock.
     */
    public RLock acquireQuotaCompletionLock(Long tenantId) {
        String lockKey = QUOTA_COMPLETE_LOCK_KEY_PREFIX + tenantId;
        try {
            RLock lock = redissonClient.getLock(lockKey);
            if (lock == null || !lock.tryLock(QUOTA_COMPLETE_LOCK_WAIT_SECONDS, TimeUnit.SECONDS)) {
                throw new RetryableException(
                        ResultEnum.SERVICE_UNAVAILABLE,
                        Map.of("reason", "quota completion lock is busy"));
            }
            return lock;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RetryableException(
                    ResultEnum.SERVICE_UNAVAILABLE,
                    Map.of("reason", "quota completion lock wait was interrupted"));
        } catch (RetryableException e) {
            throw e;
        } catch (RuntimeException e) {
            log.warn("获取上传完成配额锁失败: lockKey={}", lockKey, e);
            throw new RetryableException(
                    ResultEnum.SERVICE_UNAVAILABLE,
                    Map.of("reason", "quota completion lock is unavailable"));
        }
    }

    /**
     * Releases the tenant quota completion lock.
     */
    public void releaseQuotaCompletionLock(RLock lock, Long tenantId) {
        if (lock == null) {
            return;
        }
        try {
            lock.unlock();
        } catch (IllegalMonitorStateException e) {
            log.debug("租户配额完成锁已不属于当前线程: tenantId={}", tenantId);
        } catch (RuntimeException e) {
            log.warn("释放上传完成配额锁失败: tenantId={}", tenantId, e);
        }
    }

    /**
     * Waits for the session finalization lock in async chunk-processing workers within a bounded attempt budget.
     */
    public RLock acquireAsyncChunkFinalizationLock(String clientId, int chunkNumber) {
        RLock lock;
        try {
            lock = redissonClient.getLock(UPLOAD_FINALIZATION_LOCK_KEY_PREFIX + clientId);
            if (lock == null) {
                throw new IllegalStateException("上传会话 finalizer 锁不存在");
            }
            int attempt = 0;
            while (!lock.tryLock(ASYNC_FINALIZATION_LOCK_WAIT_SECONDS, TimeUnit.SECONDS)) {
                attempt++;
                log.info("异步分片等待会话 finalizer 锁 ({}/{}): clientId={}, chunk={}",
                        attempt, MAX_ASYNC_FINALIZATION_LOCK_ATTEMPTS, clientId, chunkNumber);
                if (attempt >= MAX_ASYNC_FINALIZATION_LOCK_ATTEMPTS) {
                    throw new RetryableException(
                            ResultEnum.SERVICE_UNAVAILABLE,
                            Map.of("reason", "async chunk finalization lock timeout"));
                }
                Thread.sleep(ASYNC_FINALIZATION_LOCK_RETRY_BACKOFF_MILLIS);
            }
            return lock;
        } catch (InterruptedException interruptedError) {
            Thread.currentThread().interrupt();
            throw new RetryableException(
                    ResultEnum.SERVICE_UNAVAILABLE,
                    Map.of("reason", "async chunk finalization lock wait was interrupted"));
        } catch (RetryableException retryableError) {
            throw retryableError;
        } catch (RuntimeException lockError) {
            throw new RetryableException(
                    ResultEnum.SERVICE_UNAVAILABLE,
                    Map.of("reason", "async chunk finalization lock is unavailable"));
        }
    }

    /**
     * Acquires the per-chunk cross-instance processing lock.
     */
    public RLock acquireChunkProcessingLock(String clientId, int chunkNumber) {
        try {
            RLock lock = redissonClient.getLock(
                    CHUNK_PROCESSING_LOCK_KEY_PREFIX + clientId + ":" + chunkNumber);
            if (lock == null) {
                throw new IllegalStateException("分片处理锁不存在");
            }
            lock.lock();
            return lock;
        } catch (RuntimeException lockError) {
            throw new RetryableException(
                    ResultEnum.SERVICE_UNAVAILABLE,
                    Map.of("reason", "chunk processing lock is unavailable"));
        }
    }

    /**
     * Releases the per-chunk processing lock.
     */
    public void releaseChunkProcessingLock(RLock lock, String clientId, int chunkNumber) {
        if (lock == null) {
            return;
        }
        try {
            lock.unlock();
        } catch (IllegalMonitorStateException e) {
            log.debug("分片处理锁已不属于当前线程: clientId={}, chunk={}", clientId, chunkNumber);
        } catch (RuntimeException e) {
            log.warn("释放分片处理锁失败: clientId={}, chunk={}", clientId, chunkNumber, e);
        }
    }

    /**
     * Reserves tenant quota and persists the PREPARE database record under the tenant quota completion lock.
     */
    public FileUploadState reserveQuotaAndPrepareStoreFile(Long userId, FileUploadState state) {
        Long tenantId = resolveTenantId(state);
        RLock lock = acquireQuotaCompletionLock(tenantId);
        try {
            FileUploadState latestState = requireLatestUploadState(
                    userId, state.getClientId(), state);
            if (latestState.isPrepareStored()) {
                if (latestState.getPreparedFileId() == null) {
                    throw new GeneralException(ResultEnum.FILE_RECORD_ERROR,
                            "上传会话缺少稳定 PREPARE 文件ID");
                }
                log.info("上传会话已完成 PREPARE 落库，跳过重复预占位: clientId={}", latestState.getClientId());
                return latestState;
            }

            if (shouldCheckQuotaForSession(latestState)) {
                quotaService.checkUploadQuota(tenantId, userId, latestState.getFileSize());
            }
            if (latestState.getPreparedFileId() == null) {
                rejectUnsupportedRecoverySchema(latestState);
                Long preparedFileId = latestState.getTargetFileId() != null
                        ? latestState.getTargetFileId()
                        : IdUtils.nextEntityId();
                if (preparedFileId == null || preparedFileId <= 0) {
                    throw new GeneralException(ResultEnum.FILE_RECORD_ERROR,
                            "无法分配稳定 PREPARE 文件ID");
                }
                latestState.setPreparedFileId(preparedFileId);
                if (latestState.isDirectUpload()) {
                    latestState.setDirectFinalizationStage(DIRECT_STAGE_PREPARE_ID_ALLOCATED);
                }
                redisStateManager.updateState(latestState);
            }
            cn.flying.dao.dto.File preparedFile = fileService.prepareStoreFileWithStableId(
                    userId,
                    latestState.getTargetFileId(),
                    latestState.getPreparedFileId(),
                    latestState.getFileName(),
                    latestState.getFileSize());
            validatePreparedFile(latestState, preparedFile, userId);
            if (latestState.isDirectUpload()) {
                latestState.setDirectFinalizationStage(DIRECT_STAGE_PREPARE_STORED);
            }
            latestState.setPrepareStored(true);
            redisStateManager.updateState(latestState);
            return latestState;
        } finally {
            releaseQuotaCompletionLock(lock, tenantId);
        }
    }

    /**
     * Reloads and verifies complete upload/processed/key state prior to final assembly.
     */
    public FileUploadState requireLatestCompletionState(
            Long userId,
            String clientId,
            FileUploadState initialState,
            int expectedChunks
    ) {
        FileUploadState latestState = requireLatestUploadState(userId, clientId, initialState);
        if (isUploadSessionCompleted(latestState)) {
            return latestState;
        }
        if (redisStateManager.isSessionPaused(clientId)) {
            throw new GeneralException(ResultEnum.FILE_UPLOAD_ERROR, "上传会话已暂停");
        }
        requireCompleteChunkState(latestState, expectedChunks);
        return latestState;
    }

    /**
     * Verifies that uploaded, processed, hash, and key checkpoints cover every chunk index.
     */
    public void requireCompleteChunkState(FileUploadState state, int expectedChunks) {
        Set<Integer> uploadedChunks = state.getUploadedChunks();
        Set<Integer> processedChunks = state.getProcessedChunks();
        Map<String, String> chunkHashes = state.getChunkHashes();
        Map<Integer, byte[]> keys = state.getKeys();
        if (isFramedV2(state)) {
            if (uploadedChunks == null
                    || processedChunks == null
                    || chunkHashes == null
                    || uploadedChunks.size() != expectedChunks
                    || processedChunks.size() != expectedChunks
                    || chunkHashes.size() != expectedChunks
                    || state.getFileDataKey() == null
                    || state.getFileDataKey().length != FramedAeadCrypto.FILE_DEK_SIZE
                    || state.getFileNonce() == null
                    || state.getFileNonce().length != FramedAeadCrypto.FILE_NONCE_SIZE
                    || state.getFramePlainSize() == null) {
                throw incompleteCompletionState(state, expectedChunks);
            }
            for (int index = 0; index < expectedChunks; index++) {
                String hash = chunkHashes.get("chunk_" + index);
                if (!uploadedChunks.contains(index)
                        || !processedChunks.contains(index)
                        || hash == null
                        || hash.isBlank()) {
                    throw incompleteCompletionState(state, expectedChunks);
                }
            }
            return;
        }
        if (uploadedChunks == null
                || processedChunks == null
                || chunkHashes == null
                || keys == null
                || uploadedChunks.size() != expectedChunks
                || processedChunks.size() != expectedChunks
                || chunkHashes.size() != expectedChunks
                || keys.size() != expectedChunks) {
            throw incompleteCompletionState(state, expectedChunks);
        }
        for (int index = 0; index < expectedChunks; index++) {
            String hash = chunkHashes.get("chunk_" + index);
            byte[] key = keys.get(index);
            if (!uploadedChunks.contains(index)
                    || !processedChunks.contains(index)
                    || hash == null
                    || hash.isBlank()
                    || key == null
                    || key.length == 0) {
                throw incompleteCompletionState(state, expectedChunks);
            }
        }
    }

    private RetryableException incompleteCompletionState(FileUploadState state, int expectedChunks) {
        int processed = state.getProcessedChunks() == null ? 0 : state.getProcessedChunks().size();
        return new RetryableException(
                ResultEnum.SERVICE_UNAVAILABLE,
                Map.of("processed", processed, "expected", expectedChunks));
    }

    /**
     * Validates that the persisted PREPARE database row matches the session identity and plan.
     */
    public void validatePreparedFile(
            FileUploadState state,
            cn.flying.dao.dto.File preparedFile,
            Long userId
    ) {
        if (preparedFile == null
                || !Objects.equals(preparedFile.getId(), state.getPreparedFileId())
                || !Objects.equals(preparedFile.getUid(), userId)
                || !Objects.equals(preparedFile.getTenantId(), state.getTenantId())
                || (state.getTargetFileId() != null
                && !Objects.equals(state.getTargetFileId(), state.getPreparedFileId()))
                || !Objects.equals(preparedFile.getFileName(), state.getFileName())
                || !Objects.equals(preparedFile.getStatus(), FileUploadStatus.PREPARE.getCode())) {
            throw new GeneralException(ResultEnum.FILE_RECORD_ERROR, "PREPARE 文件与上传会话不一致");
        }
        Long preparedSize = preparedFile.getFileSize();
        if (state.getFileSize() <= 0
                || preparedSize == null
                || preparedSize <= 0
                || preparedSize.longValue() != state.getFileSize()) {
            throw new GeneralException(ResultEnum.FILE_RECORD_ERROR, "PREPARE 文件大小与上传会话不一致");
        }
    }

    /**
     * Reads and validates the non-positive-safe prepared file ID on the session state.
     */
    public Long requirePreparedFileId(FileUploadState state) {
        Long preparedFileId = state == null ? null : state.getPreparedFileId();
        if (preparedFileId == null || preparedFileId <= 0) {
            throw new GeneralException(ResultEnum.FILE_RECORD_ERROR, "上传会话缺少稳定 PREPARE 文件ID");
        }
        return preparedFileId;
    }

    /**
     * Returns true if a direct-upload session has progressed beyond initial creation.
     */
    public boolean hasDirectFinalizationCheckpoint(FileUploadState state) {
        if (state == null || !state.isDirectUpload()) {
            return false;
        }
        String stage = state.getDirectFinalizationStage();
        return state.isPrepareStored()
                || state.getPreparedFileId() != null
                || CommonUtils.isNotEmpty(state.getContentHash())
                || (state.getDirectCompletedParts() != null && !state.getDirectCompletedParts().isEmpty())
                || state.getDirectFileId() != null
                || CommonUtils.isNotEmpty(state.getDirectFileHash())
                || CommonUtils.isNotEmpty(state.getDirectTransactionHash())
                || CommonUtils.isNotEmpty(state.getDirectManifestHash())
                || (CommonUtils.isNotEmpty(stage) && !DIRECT_STAGE_SESSION_CREATED.equals(stage));
    }

    /**
     * Reloads the latest session state and verifies ownership, recovery schema, and immutable plan.
     */
    public FileUploadState requireLatestUploadState(
            Long userId,
            String clientId,
            FileUploadState expectedState
    ) {
        if (expectedState == null || CommonUtils.isEmpty(clientId)) {
            throw new GeneralException(ResultEnum.UPLOAD_SESSION_NOT_FOUND);
        }
        FileUploadState latestState = redisStateManager.getState(clientId);
        if (latestState == null) {
            throw new GeneralException(ResultEnum.UPLOAD_SESSION_NOT_FOUND);
        }
        validateUploadOwnership(userId, latestState, clientId);
        rejectUnsupportedRecoverySchema(latestState);
        if (!hasSameUploadPlan(expectedState, latestState, clientId)) {
            throw new GeneralException(
                    ResultEnum.FILE_UPLOAD_ERROR,
                    "上传会话状态在完成期间发生变化");
        }
        return latestState;
    }

    /**
     * Compares immutable upload plan and identity fields across state snapshots.
     */
    public boolean hasSameUploadPlan(
            FileUploadState expectedState,
            FileUploadState latestState,
            String clientId
    ) {
        return Objects.equals(clientId, latestState.getClientId())
                && Objects.equals(expectedState.getTenantId(), latestState.getTenantId())
                && Objects.equals(expectedState.getUserId(), latestState.getUserId())
                && Objects.equals(expectedState.getSuid(), latestState.getSuid())
                && Objects.equals(expectedState.getTargetFileId(), latestState.getTargetFileId())
                && Objects.equals(expectedState.getFileName(), latestState.getFileName())
                && Objects.equals(expectedState.getContentType(), latestState.getContentType())
                && expectedState.getFileSize() == latestState.getFileSize()
                && expectedState.getChunkSize() == latestState.getChunkSize()
                && expectedState.getTotalChunks() == latestState.getTotalChunks()
                && expectedState.isDirectUpload() == latestState.isDirectUpload()
                && Objects.equals(
                expectedState.getRecoverySchemaVersion(),
                latestState.getRecoverySchemaVersion())
                && Objects.equals(
                expectedState.getEncryptionRecoveryVersion(),
                latestState.getEncryptionRecoveryVersion())
                && Objects.equals(
                expectedState.getEncryptionFormatVersion(),
                latestState.getEncryptionFormatVersion())
                && Objects.equals(
                expectedState.getEncryptionAlgorithmSuite(),
                latestState.getEncryptionAlgorithmSuite())
                && Arrays.equals(expectedState.getFileDataKey(), latestState.getFileDataKey())
                && Arrays.equals(expectedState.getFileNonce(), latestState.getFileNonce())
                && Objects.equals(expectedState.getFramePlainSize(), latestState.getFramePlainSize())
                && Objects.equals(expectedState.getKeyDerivation(), latestState.getKeyDerivation())
                && Objects.equals(expectedState.getNonceDerivation(), latestState.getNonceDerivation())
                && Objects.equals(expectedState.getAadSchema(), latestState.getAadSchema())
                && Objects.equals(expectedState.getTagSize(), latestState.getTagSize())
                && hasSameDirectUploadPlan(expectedState, latestState);
    }

    private boolean hasSameDirectUploadPlan(FileUploadState expectedState, FileUploadState latestState) {
        if (!expectedState.isDirectUpload()) {
            return true;
        }
        List<FileUploadState.DirectUploadPartState> expectedParts = expectedState.getDirectUploadParts();
        List<FileUploadState.DirectUploadPartState> latestParts = latestState.getDirectUploadParts();
        if (expectedParts == null || latestParts == null || expectedParts.size() != latestParts.size()) {
            return false;
        }
        for (int index = 0; index < expectedParts.size(); index++) {
            if (!hasSameDirectUploadPart(expectedParts.get(index), latestParts.get(index))) {
                return false;
            }
        }
        return true;
    }

    private boolean hasSameDirectUploadPart(
            FileUploadState.DirectUploadPartState expectedPart,
            FileUploadState.DirectUploadPartState latestPart
    ) {
        if (expectedPart == null || latestPart == null) {
            return expectedPart == latestPart;
        }
        return expectedPart.getIndex() == latestPart.getIndex()
                && expectedPart.getSize() == latestPart.getSize()
                && expectedPart.getExpiresAtEpochSeconds() == latestPart.getExpiresAtEpochSeconds()
                && Objects.equals(expectedPart.getPlainHash(), latestPart.getPlainHash())
                && Objects.equals(expectedPart.getCipherHash(), latestPart.getCipherHash())
                && Objects.equals(expectedPart.getChecksumAlgorithm(), latestPart.getChecksumAlgorithm())
                && Objects.equals(expectedPart.getUploadUrl(), latestPart.getUploadUrl())
                && Objects.equals(expectedPart.getStoragePath(), latestPart.getStoragePath())
                && Objects.equals(expectedPart.getStagingObjectName(), latestPart.getStagingObjectName())
                && Objects.equals(expectedPart.getFinalObjectName(), latestPart.getFinalObjectName())
                && Objects.equals(expectedPart.getNodeName(), latestPart.getNodeName());
    }

    /**
     * Re-checks tenant quota under the quota completion lock before irreversible file mutations.
     */
    public void recheckQuotaBeforeFinalProcessing(Long userId, FileUploadState state) {
        Long tenantId = resolveTenantId(state);
        RLock lock = acquireQuotaCompletionLock(tenantId);
        try {
            if (shouldCheckQuotaForSession(state)) {
                quotaService.checkUploadQuota(tenantId, userId, state.getFileSize());
            }
        } finally {
            releaseQuotaCompletionLock(lock, tenantId);
        }
    }

    /**
     * Checks quota when starting a brand-new file upload (skipped for target version continuations).
     */
    public void checkQuotaForNewUploadSession(Long tenantId, Long userId, long fileSize, Long targetFileId) {
        if (targetFileId != null) {
            return;
        }
        quotaService.checkUploadQuota(tenantId, userId, fileSize);
    }

    /**
     * Returns true if incremental quota should be checked for this session.
     */
    public boolean shouldCheckQuotaForSession(FileUploadState state) {
        return state != null && state.getTargetFileId() == null;
    }

    /**
     * Rejects resuming sessions currently marked for manual reconciliation.
     */
    public void rejectManualDirectUploadResume(FileUploadState state) {
        if (state != null
                && (UPLOAD_SESSION_STATUS_FINALIZATION_MANUAL_REQUIRED.equals(state.getStatus())
                || UPLOAD_SESSION_STATUS_CLEANUP_MANUAL_REQUIRED.equals(state.getStatus()))) {
            throw new GeneralException(ResultEnum.FILE_RECORD_ERROR,
                    "直传会话需要人工对账，禁止自动恢复");
        }
    }

    /**
     * Rejects prepared checkpoints lacking a positive stable primary key and preserves manual diagnostics.
     */
    public void rejectUnboundPreparedCheckpoint(FileUploadState state) {
        if (state == null
                || !state.isPrepareStored()
                || state.getPreparedFileId() != null && state.getPreparedFileId() > 0) {
            return;
        }
        retainFinalizationForManualReconciliation(
                state,
                "旧上传会话已记录 PREPARE 但缺少稳定 preparedFileId");
        throw new GeneralException(
                ResultEnum.FILE_RECORD_ERROR,
                "上传会话 PREPARE 绑定缺少稳定文件ID，无法自动恢复");
    }

    /**
     * Fails closed when session recovery schema version does not match the current version.
     */
    public void rejectUnsupportedRecoverySchema(FileUploadState state) {
        if (hasCurrentRecoverySchema(state)) {
            return;
        }
        retainFinalizationForManualReconciliation(
                state,
                "上传会话恢复协议版本缺失或不受支持");
        throw new GeneralException(
                ResultEnum.FILE_RECORD_ERROR,
                "上传会话恢复协议版本不受支持，必须人工对账");
    }

    /**
     * Returns true only when the session uses the current deterministic recovery schema version.
     */
    public boolean hasCurrentRecoverySchema(FileUploadState state) {
        return state != null
                && Objects.equals(
                state.getRecoverySchemaVersion(),
                CURRENT_RECOVERY_SCHEMA_VERSION);
    }

    /**
     * Returns true when the upload session status is already {@code completed}.
     */
    public boolean isUploadSessionCompleted(FileUploadState state) {
        return state != null && UPLOAD_SESSION_STATUS_COMPLETED.equalsIgnoreCase(state.getStatus());
    }

    /**
     * Idempotently converges Redis completion metadata for an already completed session.
     */
    public void convergeCompletedSessionState(FileUploadState state) {
        convergeCompletedSessionState(state, state.getSuid());
    }

    /**
     * Idempotently converges Redis completion metadata using an explicit verified SUID.
     */
    public void convergeCompletedSessionState(FileUploadState state, String suid) {
        try {
            redisStateManager.markCompleted(state.getClientId(), suid, 300);
        } catch (RetryableException exception) {
            throw exception;
        } catch (RuntimeException completionError) {
            throw new RetryableException(ResultEnum.SERVICE_UNAVAILABLE, completionError);
        }
    }

    /**
     * Resolves the tenant ID stored in session state, falling back to current tenant context.
     */
    public Long resolveTenantId(FileUploadState state) {
        if (state.getTenantId() != null) {
            return state.getTenantId();
        }
        return TenantContext.getTenantIdOrDefault();
    }

    /**
     * Validates tenant and user ownership of the upload session.
     */
    public void validateUploadOwnership(Long userId, FileUploadState state, String clientId) {
        Long currentTenantId = TenantContext.getTenantId();
        if (currentTenantId != null) {
            Long stateTenantId = state.getTenantId();
            if (stateTenantId == null || !stateTenantId.equals(currentTenantId)) {
                log.warn("租户无权访问上传会话: tenantId={}, clientId={}, ownerTenantId={}",
                        currentTenantId, clientId, stateTenantId);
                throw new GeneralException(ResultEnum.PERMISSION_UNAUTHORIZED, "无权访问此上传会话");
            }
        }
        Long stateUserId = state.getUserId();
        if (stateUserId == null || !stateUserId.equals(userId)) {
            log.warn("用户无权访问上传会话: userId={}, clientId={}, ownerUserId={}", userId, clientId, stateUserId);
            throw new GeneralException(ResultEnum.PERMISSION_UNAUTHORIZED, "无权访问此上传会话");
        }
    }

    /**
     * Computes progress counters and weighted percentages from Redis state.
     */
    public ProgressInfo calculateProgressInfo(FileUploadState state) {
        int totalChunks = state.getTotalChunks();
        if (totalChunks == 0) {
            return new ProgressInfo(0, 0, 0, 100, 100, 100);
        }
        int uploadedCount = state.getUploadedChunks().size();
        int processedCount = state.getProcessedChunks().size();
        int uploadProgressPercent = (int) Math.round((uploadedCount * 100.0) / totalChunks);
        int processProgressPercent = (int) Math.round((processedCount * 100.0) / totalChunks);
        int totalProgress = (int) Math.round(uploadProgressPercent * 0.3 + processProgressPercent * 0.7);
        totalProgress = Math.max(0, Math.min(100, totalProgress));

        return new ProgressInfo(totalChunks, uploadedCount, processedCount,
                uploadProgressPercent, processProgressPercent, totalProgress);
    }

    /**
     * Validates that a client-supplied filename passes pattern and control/device-name checks.
     */
    public boolean isValidFileName(String fileName) {
        if (fileName == null || fileName.trim().isEmpty()) {
            return false;
        }
        if (fileName.contains("/") || fileName.contains("\\")) {
            return false;
        }
        if (containsPotentiallyUnsafeCharacters(fileName)) {
            return false;
        }
        return SAFE_FILENAME_PATTERN.matcher(fileName).matches();
    }

    private boolean containsPotentiallyUnsafeCharacters(String fileName) {
        for (int i = 0; i < fileName.length(); i++) {
            char c = fileName.charAt(i);
            if (Character.isISOControl(c) || c == '\u202E' || c == '\u202B' || c == '\u202F') {
                return true;
            }
        }
        if (fileName.endsWith(".") || fileName.endsWith(" ")) {
            return true;
        }
        String upperName = fileName.toUpperCase();
        return upperName.matches("^(CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])$");
    }

    /**
     * Streams SHA-256 of an uploaded raw chunk file into URL-safe Base64 without padding.
     */
    public String calculateChunkHashBase64(Path chunkPath) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance(HASH_ALGORITHM);
            try (InputStream input = Files.newInputStream(chunkPath);
                 DigestInputStream digestInput = new DigestInputStream(input, digest)) {
                digestInput.transferTo(OutputStream.nullOutputStream());
            }
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 算法不可用", e);
        }
    }

    /**
     * Streams SHA-256 of a multipart file into URL-safe Base64 without padding.
     */
    public String calculateMultipartHashBase64(MultipartFile file) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance(HASH_ALGORITHM);
            try (InputStream input = file.getInputStream();
                 DigestInputStream digestInput = new DigestInputStream(input, digest)) {
                digestInput.transferTo(OutputStream.nullOutputStream());
            }
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 算法不可用", e);
        }
    }

    /**
     * Converts a URL-safe Base64 SHA-256 digest checkpoint into canonical {@code sha256:<hex>} format.
     */
    public String canonicalSha256FromBase64Url(String value) {
        if (value == null || value.length() > 128) {
            throw new GeneralException(ResultEnum.FILE_RECORD_ERROR, "分片哈希检查点无效");
        }
        try {
            byte[] decoded = Base64.getUrlDecoder().decode(value);
            if (decoded.length != 32) {
                throw new IllegalArgumentException("digest length");
            }
            return CONTENT_HASH_PREFIX + HexFormat.of().formatHex(decoded);
        } catch (IllegalArgumentException e) {
            throw new GeneralException(ResultEnum.FILE_RECORD_ERROR, "分片哈希检查点无效");
        }
    }

    /**
     * Collects ordered processed chunk files from disk for the given session.
     */
    public List<File> collectProcessedFiles(String suid, String clientId) {
        FileUploadState state = redisStateManager.getState(clientId);
        int totalChunks = 0;

        if (state != null) {
            totalChunks = state.getTotalChunks();
            log.info("------------从Redis状态获取分片数: 客户端ID={}, 总分片数={}-------------", clientId, totalChunks);
        } else {
            log.warn("无法从Redis获取上传状态: 客户端ID={}", clientId);
        }

        List<File> orderedFiles = new ArrayList<>(totalChunks);
        log.info("------------开始按顺序收集处理后的文件: 客户端ID={}, 总分片数={}-------------", clientId, totalChunks);

        for (int i = 0; i < totalChunks; i++) {
            Path chunkPath = getChunkProcessedPath(suid, clientId, i);
            if (Files.exists(chunkPath) && Files.isRegularFile(chunkPath)) {
                orderedFiles.add(chunkPath.toFile());
            } else {
                log.error("分片文件不存在或不是常规文件: 索引={}, 路径={}", i, chunkPath);
                return null;
            }
        }

        if (orderedFiles.size() != totalChunks) {
            log.error("收集的文件数量({})与预期分片数量({})不匹配: 客户端ID={}", orderedFiles.size(), totalChunks, clientId);
            return null;
        }

        return orderedFiles;
    }

    /**
     * Computes canonical SHA-256 content addresses for each processed chunk in order.
     */
    public List<String> collectCipherFileHashes(
            FileUploadState state,
            List<File> processedFiles
    ) {
        int totalChunks = state.getTotalChunks();
        List<String> orderedHashes = new ArrayList<>(totalChunks);
        if (processedFiles == null || processedFiles.size() != totalChunks) {
            return null;
        }
        byte[] buffer = new byte[BUFFER_SIZE];
        for (int index = 0; index < totalChunks; index++) {
            File processedFile = processedFiles.get(index);
            try (InputStream input = Files.newInputStream(processedFile.toPath())) {
                MessageDigest digest = MessageDigest.getInstance(HASH_ALGORITHM);
                int bytesRead;
                while ((bytesRead = input.read(buffer)) != -1) {
                    digest.update(buffer, 0, bytesRead);
                }
                orderedHashes.add(CONTENT_HASH_PREFIX + HexFormat.of().formatHex(digest.digest()));
            } catch (IOException | NoSuchAlgorithmException hashError) {
                log.error("计算密文分片内容地址失败: clientId={}, chunk={}",
                        state.getClientId(), index, hashError);
                return null;
            }
        }
        return orderedHashes;
    }

    /**
     * Validates and normalizes a canonical {@code sha256:<hex>} content hash.
     */
    public String requireContentHash(String value) {
        if (value == null || value.length() > 128) {
            throw new GeneralException(ResultEnum.FILE_RECORD_ERROR, "缺少可信的原文件内容哈希");
        }
        String normalized = value.trim().toLowerCase(Locale.ROOT);
        if (!DIRECT_SHA256_PATTERN.matcher(normalized).matches()) {
            throw new GeneralException(ResultEnum.FILE_RECORD_ERROR, "缺少可信的原文件内容哈希");
        }
        return normalized;
    }

    /**
     * Serializes file metadata and initial decryption key parameters for persistence.
     */
    public String generateFileParam(FileUploadState state) {
        if (state.getStartTime() <= 0) {
            throw new GeneralException(ResultEnum.FILE_RECORD_ERROR, "上传会话缺少稳定开始时间");
        }
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("fileName", state.getFileName());
        params.put("fileSize", state.getFileSize());
        params.put("contentType", state.getContentType());
        params.put("uploadTime", state.getStartTime());
        params.put("chunkCount", state.getTotalChunks());
        params.put("chunkSize", state.getChunkSize());
        params.put("contentHash", requireContentHash(state.getContentHash()));

        if (isFramedV2(state)) {
            byte[] fileDek = state.getFileDataKey();
            byte[] fileNonce = state.getFileNonce();
            if (fileDek == null || fileDek.length != FramedAeadCrypto.FILE_DEK_SIZE
                    || fileNonce == null || fileNonce.length != FramedAeadCrypto.FILE_NONCE_SIZE
                    || state.getFramePlainSize() == null) {
                throw new GeneralException(ResultEnum.FILE_RECORD_ERROR,
                        "framed v2 文件参数缺少稳定加密检查点");
            }
            params.put("encryptionAlgorithm", FRAMED_ENCRYPTION_ALGORITHM);
            params.put("algorithmSuite", ChunkManifestEncryption.SUITE_FRAMED_V2);
            params.put("formatVersion", FramedAeadCrypto.FORMAT_VERSION);
            params.put("fileNonce", Base64.getUrlEncoder().withoutPadding().encodeToString(fileNonce));
            params.put("framePlainSize", state.getFramePlainSize());
            params.put("keyDerivation", ChunkManifestEncryption.DERIVATION_HKDF_SHA256);
            params.put("nonceDerivation", ChunkManifestEncryption.DERIVATION_HKDF_SHA256);
            params.put("aadSchema", ChunkManifestEncryption.AAD_SCHEMA_FRAMED_V2);
            params.put("tagSize", FramedAeadCrypto.TAG_SIZE);
            params.put("initialKey", Base64.getEncoder().encodeToString(fileDek));
            try {
                return JsonConverter.toJson(params);
            } catch (Exception e) {
                log.error("生成 framed v2 文件参数失败: clientId={}", state.getClientId(), e);
                throw new GeneralException(ResultEnum.JSON_PARSE_ERROR, "生成文件参数失败");
            }
        }

        int lastChunkIndex = state.getTotalChunks() - 1;
        Map<Integer, byte[]> keys = state.getKeys();
        if (keys != null && keys.containsKey(lastChunkIndex)) {
            byte[] lastChunkKey = keys.get(lastChunkIndex);
            params.put("initialKey", Base64.getEncoder().encodeToString(lastChunkKey));
        } else {
            log.warn("无法获取最后一个分片的密钥: clientId={}, lastChunkIndex={}",
                    state.getClientId(), lastChunkIndex);
        }

        try {
            return JsonConverter.toJson(params);
        } catch (Exception e) {
            log.error("生成文件参数失败: {}", e.getMessage(), e);
            return "{}";
        }
    }

    /**
     * Resolves raw chunk file path within the session upload directory.
     */
    public Path getChunkUploadPath(String suid, String clientId, int chunkNumber) {
        return getUploadSessionDir(suid, clientId).resolve("chunk_" + chunkNumber);
    }

    /**
     * Resolves encrypted chunk file path within the session processed directory.
     */
    public Path getChunkProcessedPath(String suid, String clientId, int chunkNumber) {
        return getProcessedSessionDir(suid, clientId).resolve("encrypted_chunk_" + chunkNumber);
    }

    /**
     * Validates chunk index against total chunk count (supporting zero-byte edge case).
     */
    public boolean isValidChunkNumber(int chunkNumber, int totalChunks) {
        if (totalChunks == 0) {
            return chunkNumber == 0;
        }
        return chunkNumber >= 0 && chunkNumber < totalChunks;
    }

    /**
     * Throttles progress log emission and persists updated progress timestamp in Redis.
     */
    public void updateUploadProgress(FileUploadState state, String reason) {
        long now = System.currentTimeMillis();
        if (now - state.getLastProgressLogTime() >= PROGRESS_UPDATE_INTERVAL_MS) {
            ProgressInfo info = calculateProgressInfo(state);
            log.info("进度更新 ({}) [客户端ID: {}]: 总进度: {}%, 上传: {}/{} ({}%), 处理: {}/{} ({}%)",
                    reason, state.getClientId(), info.totalProgress(),
                    info.uploadedCount(), info.totalChunks(), info.uploadProgressPercent(),
                    info.processedCount(), info.totalChunks(), info.processProgressPercent());
            state.setLastProgressLogTime(now);
            redisStateManager.updateState(state);
        }
    }

    /**
     * Recovers a legacy proxy upload from durable DB SUCCESS to completed Redis state without replaying storage/chain calls.
     */
    public boolean recoverLegacySuccessFinalization(
            Long userId,
            String suid,
            FileUploadState state
    ) {
        if (state == null || state.isDirectUpload() || !state.isPrepareStored()) {
            return false;
        }
        Long preparedFileId = requirePreparedFileId(state);
        cn.flying.dao.dto.File persistedFile = fileService.getById(preparedFileId);
        if (persistedFile == null) {
            throw new GeneralException(ResultEnum.FILE_RECORD_ERROR, "普通上传 PREPARE 文件不存在");
        }
        if (Objects.equals(persistedFile.getStatus(), FileUploadStatus.PREPARE.getCode())) {
            return false;
        }
        if (!Objects.equals(persistedFile.getStatus(), FileUploadStatus.SUCCESS.getCode())) {
            throw new GeneralException(ResultEnum.FILE_RECORD_ERROR, "普通上传目标文件状态不可恢复");
        }

        validateLegacySuccessEvidence(userId, state, persistedFile);
        try {
            if (isFramedV2(state)) {
                List<File> processedFiles = collectProcessedFiles(suid, state.getClientId());
                List<String> cipherHashes = processedFiles == null
                        ? List.of()
                        : collectCipherFileHashes(state, processedFiles);
                Optional<ChunkManifestView> manifest = framedManifestFinalizationService.ensureManifest(
                        userId,
                        persistedFile,
                        state,
                        processedFiles == null ? List.of() : processedFiles,
                        cipherHashes == null ? List.of() : cipherHashes);
                if (manifest.isEmpty()) {
                    throw new GeneralException(ResultEnum.FILE_RECORD_ERROR,
                            "普通 v2 上传缺少 active manifest");
                }
                state.setManifestHash(manifest.get().manifestHash());
                redisStateManager.updateState(state);
            }
            cleanupLegacyTemporaryFilesStrict(state);
            redisStateManager.markCompleted(state.getClientId(), suid, 300);
        } catch (IOException | RuntimeException completionStateError) {
            throw new RetryableException(ResultEnum.SERVICE_UNAVAILABLE, completionStateError);
        }
        log.info("普通上传已从 DB SUCCESS 补齐 Redis 完成态: clientId={}, preparedFileId={}",
                state.getClientId(), preparedFileId);
        return true;
    }

    private void validateLegacySuccessEvidence(
            Long userId,
            FileUploadState state,
            cn.flying.dao.dto.File persistedFile
    ) {
        Long preparedFileId = requirePreparedFileId(state);
        Long tenantId = resolveTenantId(state);
        Long persistedSize = persistedFile.getFileSize();
        if (!Objects.equals(persistedFile.getId(), preparedFileId)
                || !Objects.equals(persistedFile.getUid(), userId)
                || !Objects.equals(persistedFile.getTenantId(), tenantId)
                || !Objects.equals(persistedFile.getFileName(), state.getFileName())
                || persistedSize == null
                || persistedSize.longValue() != state.getFileSize()
                || (state.getTargetFileId() != null
                && !Objects.equals(state.getTargetFileId(), preparedFileId))
                || CommonUtils.isEmpty(persistedFile.getFileHash())
                || CommonUtils.isEmpty(persistedFile.getTransactionHash())
                || !Objects.equals(
                requireContentHash(persistedFile.getContentHash()),
                requireContentHash(state.getContentHash()))) {
            throw new GeneralException(ResultEnum.FILE_RECORD_ERROR,
                    "普通上传 SUCCESS 记录与会话证据不一致");
        }
    }
}
