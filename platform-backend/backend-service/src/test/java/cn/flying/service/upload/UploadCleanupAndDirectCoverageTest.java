package cn.flying.service.upload;

import cn.flying.common.constant.FileUploadStatus;
import cn.flying.common.constant.ResultEnum;
import cn.flying.common.exception.GeneralException;
import cn.flying.common.exception.RetryableException;
import cn.flying.common.tenant.TenantContext;
import cn.flying.dao.dto.File;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.util.ReflectionTestUtils;
import cn.flying.dao.vo.file.DirectUploadCompletePartRequest;
import cn.flying.dao.vo.file.DirectUploadCompleteRequest;
import cn.flying.platformapi.request.CompleteDirectMultipartUploadRequest;
import cn.flying.platformapi.response.CompleteDirectMultipartUploadResponse;
import cn.flying.platformapi.response.DirectMultipartCompletedPartVO;
import cn.flying.service.manifest.ChunkManifestService;
import cn.flying.service.manifest.ChunkManifestView;
import cn.flying.dao.vo.file.DirectUploadPartRequest;
import cn.flying.dao.vo.file.DirectUploadSessionRequest;
import cn.flying.dao.vo.file.FileUploadState;
import cn.flying.platformapi.constant.Result;
import cn.flying.platformapi.request.StoreFileResponse;
import cn.flying.platformapi.request.CreateDirectMultipartUploadRequest;
import cn.flying.platformapi.response.CreateDirectMultipartUploadResponse;
import cn.flying.platformapi.response.DirectMultipartUploadPartUrl;
import cn.flying.dao.vo.file.DirectUploadSessionVO;
import cn.flying.service.FileService;
import cn.flying.service.QuotaService;
import cn.flying.service.assistant.FileUploadRedisStateManager;
import cn.flying.service.manifest.FramedManifestFinalizationService;
import cn.flying.service.remote.FileRemoteClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Targeted coverage tests for {@link UploadCleanupRecoveryService}, {@link UploadSessionSupport},
 * and {@link DirectUploadSessionService}.
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("Upload Cleanup & Direct Coverage Tests")
class UploadCleanupAndDirectCoverageTest {

    @Mock
    private FileUploadRedisStateManager redisStateManager;
    @Mock
    private FileService fileService;
    @Mock
    private QuotaService quotaService;
    @Mock
    private RedissonClient redissonClient;
    @Mock
    private FileRemoteClient fileRemoteClient;
    @Mock
    private FramedManifestFinalizationService framedManifestFinalizationService;
    @Mock
    private DirectUploadFinalizationService directUploadFinalizationService;
    @Mock
    private UploadSessionSupport mockSupport;

    private UploadSessionSupport realSupport;
    private UploadCleanupRecoveryService cleanupService;

    @TempDir
    Path tempDir;

    @BeforeEach
    void setUp() {
        realSupport = new UploadSessionSupport(
                redisStateManager, fileService, quotaService,
                redissonClient, fileRemoteClient, framedManifestFinalizationService);
        cleanupService = new UploadCleanupRecoveryService(
                redisStateManager, fileService, mockSupport, directUploadFinalizationService);
    }

    private FileUploadState baseLegacyState(String clientId) {
        FileUploadState state = new FileUploadState(1L, "doc.txt", 1024L, "text/plain", clientId, 1024, 1, null);
        state.setTenantId(1L);
        state.setSuid("suid-1");
        state.setRecoverySchemaVersion(UploadSessionSupport.CURRENT_RECOVERY_SCHEMA_VERSION);
        return state;
    }

    private FileUploadState baseDirectState(String clientId) {
        FileUploadState state = baseLegacyState(clientId);
        state.setDirectUpload(true);
        state.setDirectFinalizationStage(UploadSessionSupport.DIRECT_STAGE_PREPARE_STORED);
        state.setPreparedFileId(55L);
        return state;
    }

    @Nested
    @DisplayName("UploadSessionSupport Locks & Validation")
    class SessionSupportTests {

        @Test
        @DisplayName("async finalization & chunk locks cover retry, null lock, InterruptedException, and unlock")
        void lockAcquisitionAndReleaseBranches() throws Exception {
            RLock lock = mock(RLock.class);
            when(redissonClient.getLock(anyString())).thenReturn(lock);
            when(lock.tryLock(anyLong(), any(TimeUnit.class))).thenReturn(false, true);

            RLock acquired = realSupport.acquireAsyncChunkFinalizationLock("cid-1", 0);
            assertThat(acquired).isSameAs(lock);

            // Exhausted lock retries -> RetryableException
            when(lock.tryLock(anyLong(), any(TimeUnit.class))).thenReturn(false);
            assertThatThrownBy(() -> realSupport.acquireAsyncChunkFinalizationLock("cid-1", 1))
                    .isInstanceOf(RetryableException.class);

            // Null lock -> RetryableException
            when(redissonClient.getLock(anyString())).thenReturn(null);
            assertThatThrownBy(() -> realSupport.acquireAsyncChunkFinalizationLock("cid-1", 0))
                    .isInstanceOf(RetryableException.class);
            assertThatThrownBy(() -> realSupport.acquireChunkProcessingLock("cid-1", 0))
                    .isInstanceOf(RetryableException.class);

            // InterruptedException clears interrupt flag after test check
            when(redissonClient.getLock(anyString())).thenReturn(lock);
            when(lock.tryLock(anyLong(), any(TimeUnit.class))).thenThrow(new InterruptedException("stop"));
            try {
                assertThatThrownBy(() -> realSupport.acquireAsyncChunkFinalizationLock("cid-1", 0))
                        .isInstanceOf(RetryableException.class);
                assertThat(Thread.currentThread().isInterrupted()).isTrue();
            } finally {
                Thread.interrupted();
            }

            // Release handles null, IllegalMonitorStateException, RuntimeException
            realSupport.releaseChunkProcessingLock(null, "cid-1", 0);
            doThrow(new IllegalMonitorStateException("not owner")).when(lock).unlock();
            realSupport.releaseChunkProcessingLock(lock, "cid-1", 0);
            doThrow(new RuntimeException("redis down")).when(lock).unlock();
            realSupport.releaseChunkProcessingLock(lock, "cid-1", 0);
        }

        @Test
        @DisplayName("validatePreparedFile & hasSameUploadPlan detect identity and plan mismatches")
        void validatePreparedFileAndPlanMismatch() {
            FileUploadState expected = baseLegacyState("cid-1");
            expected.setPreparedFileId(10L);
            FileUploadState changed = baseLegacyState("cid-1");
            changed.setFileSize(2048L);

            assertThat(realSupport.hasSameUploadPlan(expected, expected, "cid-1")).isTrue();
            assertThat(realSupport.hasSameUploadPlan(expected, changed, "cid-1")).isFalse();
            assertThat(realSupport.hasSameUploadPlan(expected, expected, "other")).isFalse();

            File mismatchName = new File().setId(10L).setUid(1L).setTenantId(1L)
                    .setFileName("other.txt").setStatus(FileUploadStatus.PREPARE.getCode()).setFileSize(1024L);
            assertThatThrownBy(() -> realSupport.validatePreparedFile(expected, mismatchName, 1L))
                    .isInstanceOf(GeneralException.class);

            File wrongSize = new File().setId(10L).setUid(1L).setTenantId(1L)
                    .setFileName("doc.txt").setStatus(FileUploadStatus.PREPARE.getCode()).setFileSize(500L);
            assertThatThrownBy(() -> realSupport.validatePreparedFile(expected, wrongSize, 1L))
                    .isInstanceOf(GeneralException.class);

            assertThatThrownBy(() -> realSupport.requirePreparedFileId(null))
                    .isInstanceOf(GeneralException.class);
        }
    }

    @Nested
    @DisplayName("UploadCleanupRecoveryService")
    class CleanupRecoveryTests {

        @Test
        @DisplayName("cleanupExpiredUploadSessions categorizes active, paused, and missing sessions")
        void cleanupExpiredScanBranches() {
            long old = System.currentTimeMillis() - TimeUnit.HOURS.toMillis(30);
            long recent = System.currentTimeMillis() - TimeUnit.MINUTES.toMillis(10);

            FileUploadState activeExpired = baseLegacyState("active-exp");
            activeExpired.setLastActivityTime(old);
            FileUploadState pausedExpired = baseLegacyState("paused-exp");
            pausedExpired.setLastActivityTime(old);
            FileUploadState activeFresh = baseLegacyState("active-ok");
            activeFresh.setLastActivityTime(recent);

            when(redisStateManager.getAllActiveSessionIds())
                    .thenReturn(Set.of("active-exp", "paused-exp", "active-ok", "missing"));
            when(redisStateManager.getState("active-exp")).thenReturn(activeExpired, (FileUploadState) null);
            when(redisStateManager.getState("paused-exp")).thenReturn(pausedExpired, (FileUploadState) null);
            when(redisStateManager.getState("active-ok")).thenReturn(activeFresh);
            when(redisStateManager.getState("missing")).thenReturn(null);
            when(redisStateManager.isSessionPaused("active-exp")).thenReturn(false);
            when(redisStateManager.isSessionPaused("paused-exp")).thenReturn(true);
            when(redisStateManager.isSessionPaused("active-ok")).thenReturn(false);
            when(redisStateManager.getPauseAwareLastActivityTime(pausedExpired)).thenReturn(old);

            cleanupService.cleanupExpiredUploadSessions();

            verify(redisStateManager).clearSessionIndexes("missing");
        }

        @Test
        @DisplayName("reconcileStableTargetBeforeCleanup handles all durable PREPARE, SUCCESS, ATTESTED, and invalid states")
        void reconcileStableTargetAllBranches() {
            FileUploadState noSchema = baseLegacyState("c0");
            when(mockSupport.hasCurrentRecoverySchema(noSchema)).thenReturn(false);
            assertThat(cleanupService.reconcileStableTargetBeforeCleanup(noSchema))
                    .isEqualTo(UploadSessionSupport.CleanupDatabaseDecision.RETAIN);

            FileUploadState missingPreparedId = baseLegacyState("c1");
            missingPreparedId.setPrepareStored(true);
            when(mockSupport.hasCurrentRecoverySchema(missingPreparedId)).thenReturn(true);
            assertThat(cleanupService.reconcileStableTargetBeforeCleanup(missingPreparedId))
                    .isEqualTo(UploadSessionSupport.CleanupDatabaseDecision.RETAIN);

            FileUploadState noTarget = baseLegacyState("c2");
            when(mockSupport.hasCurrentRecoverySchema(noTarget)).thenReturn(true);
            assertThat(cleanupService.reconcileStableTargetBeforeCleanup(noTarget))
                    .isEqualTo(UploadSessionSupport.CleanupDatabaseDecision.ALLOW_DELETE);

            FileUploadState invalidUser = baseLegacyState("c3");
            invalidUser.setPreparedFileId(55L);
            invalidUser.setUserId(-1L);
            when(mockSupport.hasCurrentRecoverySchema(invalidUser)).thenReturn(true);
            assertThat(cleanupService.reconcileStableTargetBeforeCleanup(invalidUser))
                    .isEqualTo(UploadSessionSupport.CleanupDatabaseDecision.RETAIN);

            // Persisted row null -> RETAIN
            FileUploadState s = baseLegacyState("c4");
            s.setPreparedFileId(55L);
            s.setPrepareStored(true);
            when(mockSupport.hasCurrentRecoverySchema(s)).thenReturn(true);
            when(fileService.getById(55L)).thenReturn(null);
            assertThat(cleanupService.reconcileStableTargetBeforeCleanup(s))
                    .isEqualTo(UploadSessionSupport.CleanupDatabaseDecision.RETAIN);

            // Persisted SUCCESS + legacy recovered
            File successFile = new File().setId(55L).setUid(1L).setStatus(FileUploadStatus.SUCCESS.getCode());
            when(fileService.getById(55L)).thenReturn(successFile);
            when(mockSupport.recoverLegacySuccessFinalization(1L, "suid-1", s)).thenReturn(true, false);
            assertThat(cleanupService.reconcileStableTargetBeforeCleanup(s))
                    .isEqualTo(UploadSessionSupport.CleanupDatabaseDecision.RECOVERED);
            assertThat(cleanupService.reconcileStableTargetBeforeCleanup(s))
                    .isEqualTo(UploadSessionSupport.CleanupDatabaseDecision.RETAIN);

            // PREPARE + CHAIN_ATTESTING -> RETAIN
            File prepareFile = new File().setId(55L).setUid(1L).setStatus(FileUploadStatus.PREPARE.getCode());
            when(fileService.getById(55L)).thenReturn(prepareFile);
            when(fileService.getFinalizationRecoveryPhase(1L, 55L))
                    .thenReturn(FileService.FinalizationRecoveryPhase.CHAIN_ATTESTING);
            assertThat(cleanupService.reconcileStableTargetBeforeCleanup(s))
                    .isEqualTo(UploadSessionSupport.CleanupDatabaseDecision.RETAIN);

            // PREPARE + CHAIN_ATTESTED -> missing processed files marks pending recovery
            when(fileService.getFinalizationRecoveryPhase(1L, 55L))
                    .thenReturn(FileService.FinalizationRecoveryPhase.CHAIN_ATTESTED);
            when(mockSupport.collectProcessedFiles("suid-1", "c4")).thenReturn(null);
            assertThat(cleanupService.reconcileStableTargetBeforeCleanup(s))
                    .isEqualTo(UploadSessionSupport.CleanupDatabaseDecision.RETAIN);

            // PREPARE + CLAIMED + markFileUploadFailed true -> ALLOW_DELETE
            when(fileService.getFinalizationRecoveryPhase(1L, 55L))
                    .thenReturn(FileService.FinalizationRecoveryPhase.CLAIMED);
            when(fileService.markFileUploadFailed(1L, 55L)).thenReturn(true);
            assertThat(cleanupService.reconcileStableTargetBeforeCleanup(s))
                    .isEqualTo(UploadSessionSupport.CleanupDatabaseDecision.ALLOW_DELETE);

            // markFileUploadFailed false + concurrent SUCCESS -> RECOVERED
            when(fileService.markFileUploadFailed(1L, 55L)).thenReturn(false);
            when(fileService.getById(55L)).thenReturn(prepareFile, successFile);
            when(mockSupport.recoverLegacySuccessFinalization(1L, "suid-1", s)).thenReturn(true);
            assertThat(cleanupService.reconcileStableTargetBeforeCleanup(s))
                    .isEqualTo(UploadSessionSupport.CleanupDatabaseDecision.RECOVERED);
        }

        @Test
        @DisplayName("cleanupUploadSessionInternal covers legacy SUID/dir cleanup and direct checkpoint recovery failures")
        void cleanupSessionAndDirectRecovery() {
            FileUploadState direct = baseDirectState("cid-dir");
            direct.setDirectCompletedParts(List.of(new FileUploadState.DirectUploadCompletedPartState(
                    0, "p/0", 1024L, "etag-0", "sha256:aa", "sha256:aa", "SHA-256")));
            when(redisStateManager.getState("cid-dir")).thenReturn(direct);
            when(mockSupport.hasSameUploadPlan(any(), any(), eq("cid-dir"))).thenReturn(true);
            when(mockSupport.hasCurrentRecoverySchema(direct)).thenReturn(true);
            when(mockSupport.hasDirectFinalizationCheckpoint(direct)).thenReturn(true);
            when(mockSupport.isSafeDirectUploadEtag("etag-0")).thenReturn(true);
            when(redisStateManager.executeWithSessionStateLock(eq("cid-dir"), any())).thenAnswer(inv -> {
                @SuppressWarnings("unchecked")
                Function<FileUploadState, Boolean> fn = inv.getArgument(1);
                return fn.apply(direct);
            });

            // Simulate direct recovery failure under CHAIN_ATTESTING -> CLAIMED
            direct.setDirectFinalizationStage(UploadSessionSupport.DIRECT_STAGE_CHAIN_ATTESTING);
            when(directUploadFinalizationService.completeDirectUploadWithFinalizationLock(
                    anyLong(), eq("cid-dir"), any(), eq(direct)))
                    .thenThrow(new RuntimeException("chain err"));
            when(fileService.getFinalizationRecoveryPhase(1L, 55L))
                    .thenReturn(FileService.FinalizationRecoveryPhase.CLAIMED);

            assertThat(cleanupService.cleanupUploadSessionInternal("suid-1", "cid-dir")).isFalse();
            verify(redisStateManager).updateState(direct);

            // Retry cap reached on legacy session
            FileUploadState maxed = baseLegacyState("cid-max");
            maxed.setCleanupRetryCount(UploadSessionSupport.MAX_CLEANUP_RETRIES);
            when(redisStateManager.getState("cid-max")).thenReturn(maxed);
            when(mockSupport.hasSameUploadPlan(any(), any(), eq("cid-max"))).thenReturn(true);
            when(mockSupport.hasCurrentRecoverySchema(maxed)).thenReturn(true);
            when(redisStateManager.executeWithSessionStateLock(eq("cid-max"), any())).thenAnswer(inv -> {
                @SuppressWarnings("unchecked")
                Function<FileUploadState, Boolean> fn = inv.getArgument(1);
                return fn.apply(maxed);
            });
            assertThat(cleanupService.cleanupUploadSessionInternal("suid-1", "cid-max")).isFalse();
            verify(mockSupport).retainCleanupForManualReconciliation(eq(maxed), anyString());
        }

        @Test
        @DisplayName("cleanupExpiredUploadSessions isolates single-session failures and rejects out-of-bounds temp dirs")
        void cleanupExpiredIsolatesFailuresAndRejectsOutOfBoundsPaths() throws Exception {
            long old = System.currentTimeMillis() - TimeUnit.HOURS.toMillis(30);
            FileUploadState badState = baseLegacyState("cid-boom");
            badState.setLastActivityTime(old);
            FileUploadState traversalState = baseLegacyState("cid-traversal");
            traversalState.setLastActivityTime(old);
            traversalState.setUploadTempPath("/etc/passwd");
            traversalState.setProcessedTempPath("/tmp/outside");

            Set<String> orderedIds = new java.util.LinkedHashSet<>(List.of("cid-boom", "cid-traversal"));
            when(redisStateManager.getAllActiveSessionIds()).thenReturn(orderedIds);
            when(redisStateManager.getState("cid-boom")).thenReturn(badState);
            when(redisStateManager.getState("cid-traversal")).thenReturn(traversalState);
            when(redisStateManager.isSessionPaused(anyString())).thenReturn(false);

            when(mockSupport.acquireUploadFinalizationLock("cid-boom"))
                    .thenThrow(new IllegalStateException("lock backend glitch"));
            RLock lock = mock(RLock.class);
            when(mockSupport.acquireUploadFinalizationLock("cid-traversal")).thenReturn(lock);
            when(mockSupport.hasSameUploadPlan(any(), any(), eq("cid-traversal"))).thenReturn(true);
            when(mockSupport.hasCurrentRecoverySchema(traversalState)).thenReturn(true);
            when(mockSupport.requireContainedUploadDirectory("/etc/passwd"))
                    .thenThrow(new java.io.IOException("拒绝访问越界临时目录"));
            when(redisStateManager.executeWithSessionStateLock(eq("cid-traversal"), any())).thenAnswer(inv -> {
                @SuppressWarnings("unchecked")
                Function<FileUploadState, Boolean> fn = inv.getArgument(1);
                return fn.apply(traversalState);
            });

            cleanupService.cleanupExpiredUploadSessions();

            verify(mockSupport).recordCleanupFailure(eq(traversalState), eq(0), any(java.io.IOException.class));
            verify(redisStateManager, never()).removeSession(eq("cid-traversal"), anyString());

            // Verify real containment helper accepts valid nested dirs and rejects escapes
            assertThatThrownBy(() -> realSupport.requireContainedSessionDirectory(
                    "../outside", UploadSessionSupport.UPLOAD_BASE_DIR))
                    .isInstanceOf(java.io.IOException.class);
            assertThat(realSupport.requireContainedSessionDirectory(
                    UploadSessionSupport.UPLOAD_BASE_DIR + "/suid/cid",
                    UploadSessionSupport.UPLOAD_BASE_DIR))
                    .endsWithRaw(Path.of("uploads/suid/cid"));
        }
    }

    @Nested
    @DisplayName("DirectUploadSessionService")
    class DirectSessionTests {

        @Test
        @DisplayName("validateDirectUploadParts & abortDirectUpload enforce part integrity and lock/checkpoint guards")
        void validatePartsAndAbort() {
            DirectUploadSessionService service = new DirectUploadSessionService(
                    redisStateManager, fileRemoteClient, mockSupport, cleanupService);

            String validHash = "sha256:" + "a".repeat(64);
            DirectUploadSessionRequest req = new DirectUploadSessionRequest();
            req.setFileName("test.txt");
            req.setFileSize(100L);
            req.setChunkSize(100);
            req.setTotalChunks(1);
            req.setContentType("text/plain");

            DirectUploadPartRequest badHashPart = new DirectUploadPartRequest();
            badHashPart.setIndex(0);
            badHashPart.setSize(100L);
            badHashPart.setPlainHash(validHash);
            badHashPart.setCipherHash("sha256:" + "b".repeat(64));
            badHashPart.setChecksumAlgorithm("SHA-256");
            req.setParts(List.of(badHashPart));

            when(mockSupport.isValidFileName("test.txt")).thenReturn(true);
            when(mockSupport.expectedDirectChunkSize(100L, 100, 0, 1)).thenReturn(100L);
            when(mockSupport.normalizeDirectUploadHash(validHash)).thenReturn(validHash);
            when(mockSupport.normalizeDirectUploadHash("sha256:" + "b".repeat(64)))
                    .thenReturn("sha256:" + "b".repeat(64));

            assertThatThrownBy(() -> service.startDirectUpload(1L, req))
                    .isInstanceOf(GeneralException.class)
                    .extracting(e -> ((GeneralException) e).getData())
                    .isEqualTo("未加密直传分片的明文哈希与密文哈希必须一致");

            // Bad algorithm
            badHashPart.setCipherHash(validHash);
            badHashPart.setChecksumAlgorithm("MD5");
            assertThatThrownBy(() -> service.startDirectUpload(1L, req))
                    .isInstanceOf(GeneralException.class)
                    .extracting(e -> ((GeneralException) e).getData())
                    .isEqualTo("直传分片校验算法仅支持 SHA-256");

            // abortDirectUpload branches
            FileUploadState s = baseDirectState("cid-abort");
            s.setTargetFileId(null);
            s.setPreparedFileId(null);
            when(redisStateManager.getState("cid-abort")).thenReturn(s);
            when(mockSupport.hasSameUploadPlan(s, s, "cid-abort")).thenReturn(true);
            when(mockSupport.hasDirectFinalizationCheckpoint(s)).thenReturn(true, false);
            assertThatThrownBy(() -> service.abortDirectUpload(1L, "cid-abort"))
                    .isInstanceOf(RetryableException.class);

            when(mockSupport.hasCurrentRecoverySchema(s)).thenReturn(true);
            assertThat(service.abortDirectUpload(1L, "cid-abort")).isTrue();
            verify(mockSupport).abortDirectUploadStorage("cid-abort", s);

            // Null / oversized / duplicate index / empty hash validations
            req.setParts(List.of(new DirectUploadPartRequest()));
            assertThatThrownBy(() -> service.startDirectUpload(1L, req)).isInstanceOf(GeneralException.class);
            badHashPart.setIndex(-1);
            req.setParts(List.of(badHashPart));
            assertThatThrownBy(() -> service.startDirectUpload(1L, req)).isInstanceOf(GeneralException.class);
            badHashPart.setIndex(0);
            badHashPart.setSize(null);
            assertThatThrownBy(() -> service.startDirectUpload(1L, req)).isInstanceOf(GeneralException.class);
            badHashPart.setSize(50L);
            assertThatThrownBy(() -> service.startDirectUpload(1L, req)).isInstanceOf(GeneralException.class);
            badHashPart.setSize(100L);
            badHashPart.setPlainHash("");
            assertThatThrownBy(() -> service.startDirectUpload(1L, req)).isInstanceOf(GeneralException.class);
            badHashPart.setPlainHash("sha256:" + "a".repeat(70));
            assertThatThrownBy(() -> service.startDirectUpload(1L, req)).isInstanceOf(GeneralException.class);
            badHashPart.setPlainHash("invalid-pattern");
            badHashPart.setCipherHash("invalid-pattern");
            when(mockSupport.normalizeDirectUploadHash("invalid-pattern")).thenReturn("invalid-pattern");
            assertThatThrownBy(() -> service.startDirectUpload(1L, req)).isInstanceOf(GeneralException.class);

            // Null session abort -> false
            when(redisStateManager.getState("missing-abort")).thenReturn(null);
            assertThat(service.abortDirectUpload(1L, "missing-abort")).isFalse();
        }

        @Test
        @DisplayName("DirectUploadSessionService storage mapping, part response validation, and URL safety cover edge branches")
        void directPartValidationAndResponseMapping() {
            DirectUploadSessionService service = new DirectUploadSessionService(
                    redisStateManager, fileRemoteClient, mockSupport, cleanupService);
            String validHash = "sha256:" + "a".repeat(64);
            DirectUploadSessionRequest req = new DirectUploadSessionRequest();
            req.setFileName("doc.txt");
            req.setFileSize(1024L);
            req.setChunkSize(1024);
            req.setTotalChunks(1);
            req.setContentType("text/plain");
            DirectUploadPartRequest part = new DirectUploadPartRequest();
            part.setIndex(0);
            part.setSize(1024L);
            part.setPlainHash(validHash);
            part.setCipherHash(validHash);
            part.setChecksumAlgorithm("SHA-256");
            req.setParts(List.of(part));

            when(mockSupport.normalizeDirectUploadHash(validHash)).thenReturn(validHash);
            when(mockSupport.normalizeChecksumAlgorithm("SHA-256")).thenReturn("SHA-256");

            CreateDirectMultipartUploadRequest createReq = ReflectionTestUtils.invokeMethod(
                    service, "toStorageCreateRequest", "cid-m", req);
            assertThat(createReq.sessionId()).isEqualTo("cid-m");

            long futureExp = java.time.Instant.now().getEpochSecond() + 600;
            String sp = "storage/tenant/1/chunk/" + validHash;
            String stg = "tenant/1/staging/direct-upload/cid-m/part-0";
            String fin = "tenant/1/" + validHash;

            // Invalid CreateDirectMultipartUploadResponse shapes
            assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(
                    service, "validateAndBuildDirectUploadPartStates", "cid-m", 1L, req, null))
                    .isInstanceOf(GeneralException.class);
            assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(
                    service, "validateAndBuildDirectUploadPartStates", "cid-m", 1L, req,
                    new CreateDirectMultipartUploadResponse("other", List.of())))
                    .isInstanceOf(GeneralException.class);
            assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(
                    service, "validateAndBuildDirectUploadPartStates", "cid-m", 1L, req,
                    new CreateDirectMultipartUploadResponse("cid-m", List.of(
                            new DirectMultipartUploadPartUrl(5, "https://node1.example/put", futureExp, sp, stg, fin, "node1", 1024L)))))
                    .isInstanceOf(GeneralException.class);
            assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(
                    service, "validateAndBuildDirectUploadPartStates", "cid-m", 1L, req,
                    new CreateDirectMultipartUploadResponse("cid-m", List.of(
                            new DirectMultipartUploadPartUrl(0, "ftp://bad", futureExp, sp, stg, fin, "node1", 1024L)))))
                    .isInstanceOf(GeneralException.class);
            assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(
                    service, "validateAndBuildDirectUploadPartStates", "cid-m", 1L, req,
                    new CreateDirectMultipartUploadResponse("cid-m", List.of(
                            new DirectMultipartUploadPartUrl(0, "https://node1.example/put", futureExp, sp, stg, fin, "bad node!", 1024L)))))
                    .isInstanceOf(GeneralException.class);
            assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(
                    service, "validateAndBuildDirectUploadPartStates", "cid-m", 1L, req,
                    new CreateDirectMultipartUploadResponse("cid-m", List.of(
                            new DirectMultipartUploadPartUrl(0, "https://node1.example/put", 10L, sp, stg, fin, "node1", 1024L)))))
                    .isInstanceOf(GeneralException.class);

            // Valid mapping + toDirectUploadSessionVO
            @SuppressWarnings("unchecked")
            List<FileUploadState.DirectUploadPartState> built = ReflectionTestUtils.invokeMethod(
                    service, "validateAndBuildDirectUploadPartStates", "cid-m", 1L, req,
                    new CreateDirectMultipartUploadResponse("cid-m", List.of(
                            new DirectMultipartUploadPartUrl(0, "http://node1.example/put?x=1", futureExp, sp, stg, fin, "node1", 1024L))));
            assertThat(built).hasSize(1);

            FileUploadState st = baseDirectState("cid-m");
            st.setDirectUploadParts(built);
            DirectUploadSessionVO vo = ReflectionTestUtils.invokeMethod(service, "toDirectUploadSessionVO", st, true);
            assertThat(vo.isResumed()).isTrue();
            assertThat(vo.getParts()).hasSize(1);

            // URL & node safety edge checks
            assertThat((Boolean) ReflectionTestUtils.invokeMethod(service, "isSafeDirectUploadUrl", "")).isFalse();
            assertThat((Boolean) ReflectionTestUtils.invokeMethod(service, "isSafeDirectUploadUrl", "not a url")).isFalse();
            assertThat((Boolean) ReflectionTestUtils.invokeMethod(service, "isSafeDirectUploadUrl", "https://u:p@host/p")).isFalse();
            assertThat((Boolean) ReflectionTestUtils.invokeMethod(service, "isSafeDirectUploadUrl", "https://host/p#frag")).isFalse();
            assertThat((Boolean) ReflectionTestUtils.invokeMethod(service, "isSafeDirectStorageNode", (String) null)).isFalse();
        }
    }

    @Nested
    @DisplayName("UploadSessionSupport Comprehensive Field & Recovery Guards")
    class SessionSupportExtendedTests {

        @Test
        @DisplayName("hasSameUploadPlan & hasSameDirectUploadPart exercise every single mismatch branch")
        void hasSameUploadPlanFieldMutations() {
            FileUploadState base = baseDirectState("cid-p");
            base.setTargetFileId(77L);
            base.setEncryptionRecoveryVersion(2);
            base.setEncryptionFormatVersion(2);
            base.setEncryptionAlgorithmSuite("FRAMED_AEAD_V2");
            base.setFileDataKey(new byte[]{1, 2});
            base.setFileNonce(new byte[]{3, 4});
            base.setFramePlainSize(1024);
            base.setKeyDerivation("HKDF");
            base.setNonceDerivation("HKDF");
            base.setAadSchema("v2");
            base.setTagSize(16);
            base.setDirectUploadParts(List.of(new FileUploadState.DirectUploadPartState(
                    0, 1024L, "p", "c", "SHA-256", "http://u", 1000L, "path", "stg", "fin", "node1")));

            List<Consumer<FileUploadState>> mutators = List.of(
                    s -> s.setTenantId(2L),
                    s -> s.setUserId(2L),
                    s -> s.setSuid("other"),
                    s -> s.setTargetFileId(88L),
                    s -> s.setFileName("x.txt"),
                    s -> s.setContentType("image/png"),
                    s -> s.setFileSize(2048L),
                    s -> s.setChunkSize(512),
                    s -> s.setTotalChunks(2),
                    s -> s.setDirectUpload(false),
                    s -> s.setRecoverySchemaVersion(9),
                    s -> s.setEncryptionRecoveryVersion(9),
                    s -> s.setEncryptionFormatVersion(1),
                    s -> s.setEncryptionAlgorithmSuite("AES-GCM"),
                    s -> s.setFileDataKey(new byte[]{9}),
                    s -> s.setFileNonce(new byte[]{9}),
                    s -> s.setFramePlainSize(2048),
                    s -> s.setKeyDerivation("NONE"),
                    s -> s.setNonceDerivation("NONE"),
                    s -> s.setAadSchema("v1"),
                    s -> s.setTagSize(12),
                    s -> s.setDirectUploadParts(null),
                    s -> s.setDirectUploadParts(List.of(new FileUploadState.DirectUploadPartState(
                            0, 999L, "p", "c", "SHA-256", "http://u", 1000L, "path", "stg", "fin", "node1"))),
                    s -> s.setDirectUploadParts(List.of(new FileUploadState.DirectUploadPartState(
                            0, 1024L, "p", "c", "SHA-256", "http://u", 2000L, "path", "stg", "fin", "node1"))),
                    s -> s.setDirectUploadParts(List.of(new FileUploadState.DirectUploadPartState(
                            0, 1024L, "p2", "c", "SHA-256", "http://u", 1000L, "path", "stg", "fin", "node1"))),
                    s -> s.setDirectUploadParts(List.of(new FileUploadState.DirectUploadPartState(
                            0, 1024L, "p", "c2", "SHA-256", "http://u", 1000L, "path", "stg", "fin", "node1"))),
                    s -> s.setDirectUploadParts(List.of(new FileUploadState.DirectUploadPartState(
                            0, 1024L, "p", "c", "MD5", "http://u", 1000L, "path", "stg", "fin", "node1"))),
                    s -> s.setDirectUploadParts(List.of(new FileUploadState.DirectUploadPartState(
                            0, 1024L, "p", "c", "SHA-256", "http://u2", 1000L, "path", "stg", "fin", "node1"))),
                    s -> s.setDirectUploadParts(List.of(new FileUploadState.DirectUploadPartState(
                            0, 1024L, "p", "c", "SHA-256", "http://u", 1000L, "path2", "stg", "fin", "node1"))),
                    s -> s.setDirectUploadParts(List.of(new FileUploadState.DirectUploadPartState(
                            0, 1024L, "p", "c", "SHA-256", "http://u", 1000L, "path", "stg2", "fin", "node1"))),
                    s -> s.setDirectUploadParts(List.of(new FileUploadState.DirectUploadPartState(
                            0, 1024L, "p", "c", "SHA-256", "http://u", 1000L, "path", "stg", "fin2", "node1"))),
                    s -> s.setDirectUploadParts(List.of(new FileUploadState.DirectUploadPartState(
                            0, 1024L, "p", "c", "SHA-256", "http://u", 1000L, "path", "stg", "fin", "node2")))
            );
            for (Consumer<FileUploadState> mutator : mutators) {
                FileUploadState copy = baseDirectState("cid-p");
                copy.setTargetFileId(77L);
                copy.setEncryptionRecoveryVersion(2);
                copy.setEncryptionFormatVersion(2);
                copy.setEncryptionAlgorithmSuite("FRAMED_AEAD_V2");
                copy.setFileDataKey(new byte[]{1, 2});
                copy.setFileNonce(new byte[]{3, 4});
                copy.setFramePlainSize(1024);
                copy.setKeyDerivation("HKDF");
                copy.setNonceDerivation("HKDF");
                copy.setAadSchema("v2");
                copy.setTagSize(16);
                copy.setDirectUploadParts(List.of(new FileUploadState.DirectUploadPartState(
                        0, 1024L, "p", "c", "SHA-256", "http://u", 1000L, "path", "stg", "fin", "node1")));
                mutator.accept(copy);
                assertThat(realSupport.hasSameUploadPlan(base, copy, "cid-p")).isFalse();
            }
        }

        @Test
        @DisplayName("generateFileParam & validateUploadTargetFile cover legacy, framed v2, and mismatch cases")
        void fileParamAndTargetValidation() {
            FileUploadState s = baseLegacyState("cid-gp");
            s.setStartTime(0L);
            assertThatThrownBy(() -> realSupport.generateFileParam(s)).isInstanceOf(GeneralException.class);

            s.setStartTime(1000L);
            s.setContentHash("sha256:" + "a".repeat(64));
            assertThat(realSupport.generateFileParam(s)).contains("chunkSize");

            s.setEncryptionFormatVersion(2);
            s.setEncryptionAlgorithmSuite(cn.flying.service.manifest.ChunkManifestEncryption.SUITE_FRAMED_V2);
            assertThatThrownBy(() -> realSupport.generateFileParam(s)).isInstanceOf(GeneralException.class);
            s.setFileDataKey(new byte[32]);
            s.setFileNonce(new byte[16]);
            s.setFramePlainSize(65536);
            assertThat(realSupport.generateFileParam(s)).contains(cn.flying.service.manifest.ChunkManifestEncryption.SUITE_FRAMED_V2);

            // validateUploadTargetFile guards
            realSupport.validateUploadTargetFile(1L, "doc.txt", 1024L, null);
            when(fileService.getById(99L)).thenReturn(null);
            assertThatThrownBy(() -> realSupport.validateUploadTargetFile(1L, "doc.txt", 1024L, 99L))
                    .isInstanceOf(GeneralException.class);

            File wrongUid = new File().setId(99L).setUid(2L);
            when(fileService.getById(99L)).thenReturn(wrongUid);
            assertThatThrownBy(() -> realSupport.validateUploadTargetFile(1L, "doc.txt", 1024L, 99L))
                    .isInstanceOf(GeneralException.class);

            File notPrepare = new File().setId(99L).setUid(1L).setStatus(FileUploadStatus.SUCCESS.getCode());
            when(fileService.getById(99L)).thenReturn(notPrepare);
            assertThatThrownBy(() -> realSupport.validateUploadTargetFile(1L, "doc.txt", 1024L, 99L))
                    .isInstanceOf(GeneralException.class);

            File wrongName = new File().setId(99L).setUid(1L).setStatus(FileUploadStatus.PREPARE.getCode())
                    .setFileName("other.txt").setFileSize(1024L);
            when(fileService.getById(99L)).thenReturn(wrongName);
            assertThatThrownBy(() -> realSupport.validateUploadTargetFile(1L, "doc.txt", 1024L, 99L))
                    .isInstanceOf(GeneralException.class);

            File wrongSize = new File().setId(99L).setUid(1L).setStatus(FileUploadStatus.PREPARE.getCode())
                    .setFileName("doc.txt").setFileSize(2048L);
            when(fileService.getById(99L)).thenReturn(wrongSize);
            assertThatThrownBy(() -> realSupport.validateUploadTargetFile(1L, "doc.txt", 1024L, 99L))
                    .isInstanceOf(GeneralException.class);

            File validTarget = new File().setId(99L).setUid(1L).setStatus(FileUploadStatus.PREPARE.getCode())
                    .setFileName("doc.txt").setFileSize(1024L);
            when(fileService.getById(99L)).thenReturn(validTarget);
            realSupport.validateUploadTargetFile(1L, "doc.txt", 1024L, 99L);
        }

        @Test
        @DisplayName("UploadSessionSupport utilities cover IO cleanup, hashes, ownership, filenames, and fail-closed guards")
        void sessionSupportUtilityValidationAndHashBranches() throws Exception {
            // Directory cleanup & tryDelete
            realSupport.cleanupDirectory(tempDir.resolve("missing-dir"));
            Path populatedDir = Files.createDirectory(tempDir.resolve("populated"));
            Files.writeString(populatedDir.resolve("a.txt"), "hello");
            realSupport.cleanupDirectory(populatedDir);
            assertThat(Files.exists(populatedDir)).isFalse();

            realSupport.tryDelete(tempDir.resolve("missing-file"));
            Path nonEmptyDir = Files.createDirectory(tempDir.resolve("non-empty"));
            Files.writeString(nonEmptyDir.resolve("child.txt"), "x");
            realSupport.tryDelete(nonEmptyDir);
            assertThat(Files.exists(nonEmptyDir)).isTrue();

            // Hash/algorithm/chunkSize/etag normalization helpers
            assertThat(realSupport.normalizeDirectUploadHash(null)).isEmpty();
            assertThat(realSupport.normalizeDirectUploadHash("  SHA256:AB ")).isEqualTo("sha256:ab");
            assertThat(realSupport.normalizeChecksumAlgorithm("")).isEqualTo("SHA-256");
            assertThat(realSupport.normalizeChecksumAlgorithm("sha-256")).isEqualTo("SHA-256");
            assertThat(realSupport.normalizeChecksumAlgorithm("SHA-512")).isEqualTo("SHA-512");
            assertThat(realSupport.expectedDirectChunkSize(1050L, 1000, 0, 2)).isEqualTo(1000L);
            assertThat(realSupport.expectedDirectChunkSize(1050L, 1000, 1, 2)).isEqualTo(50L);
            assertThat(realSupport.isSafeDirectUploadEtag(null)).isFalse();
            assertThat(realSupport.isSafeDirectUploadEtag("")).isFalse();
            assertThat(realSupport.isSafeDirectUploadEtag("a".repeat(256))).isFalse();
            assertThat(realSupport.isSafeDirectUploadEtag("bad etag")).isFalse();
            assertThat(realSupport.isSafeDirectUploadEtag("\"etag-1\"")).isTrue();

            // Quota, manual reconciliation, unbound prepared checkpoint, unsupported schema
            realSupport.checkQuotaForNewUploadSession(1L, 1L, 100L, 99L);
            realSupport.checkQuotaForNewUploadSession(1L, 1L, 100L, null);
            verify(quotaService).checkUploadQuota(1L, 1L, 100L);

            FileUploadState s = baseDirectState("cid-util");
            assertThat(realSupport.shouldCheckQuotaForSession(null)).isFalse();
            assertThat(realSupport.shouldCheckQuotaForSession(s)).isTrue();
            s.setTargetFileId(77L);
            assertThat(realSupport.shouldCheckQuotaForSession(s)).isFalse();

            realSupport.rejectManualDirectUploadResume(null);
            realSupport.rejectManualDirectUploadResume(s);
            s.setStatus(UploadSessionSupport.UPLOAD_SESSION_STATUS_FINALIZATION_MANUAL_REQUIRED);
            assertThatThrownBy(() -> realSupport.rejectManualDirectUploadResume(s)).isInstanceOf(GeneralException.class);
            s.setStatus(UploadSessionSupport.UPLOAD_SESSION_STATUS_CLEANUP_MANUAL_REQUIRED);
            assertThatThrownBy(() -> realSupport.rejectManualDirectUploadResume(s)).isInstanceOf(GeneralException.class);
            s.setStatus("uploading");

            realSupport.rejectUnboundPreparedCheckpoint(null);
            s.setPrepareStored(false);
            realSupport.rejectUnboundPreparedCheckpoint(s);
            s.setPrepareStored(true);
            s.setPreparedFileId(55L);
            realSupport.rejectUnboundPreparedCheckpoint(s);
            s.setPreparedFileId(null);
            assertThatThrownBy(() -> realSupport.rejectUnboundPreparedCheckpoint(s)).isInstanceOf(GeneralException.class);

            realSupport.rejectUnsupportedRecoverySchema(s);
            s.setRecoverySchemaVersion(999);
            assertThatThrownBy(() -> realSupport.rejectUnsupportedRecoverySchema(s)).isInstanceOf(GeneralException.class);
            s.setRecoverySchemaVersion(UploadSessionSupport.CURRENT_RECOVERY_SCHEMA_VERSION);

            // Session completed convergence & RetryableException wrapping
            assertThat(realSupport.isUploadSessionCompleted(null)).isFalse();
            s.setStatus("completed");
            assertThat(realSupport.isUploadSessionCompleted(s)).isTrue();
            realSupport.convergeCompletedSessionState(s);
            doThrow(new RetryableException(ResultEnum.SERVICE_UNAVAILABLE))
                    .when(redisStateManager).markCompleted(eq("cid-util"), eq("suid-1"), eq(300L));
            assertThatThrownBy(() -> realSupport.convergeCompletedSessionState(s)).isInstanceOf(RetryableException.class);
            doThrow(new RuntimeException("redis down"))
                    .when(redisStateManager).markCompleted(eq("cid-util"), eq("suid-1"), eq(300L));
            assertThatThrownBy(() -> realSupport.convergeCompletedSessionState(s)).isInstanceOf(RetryableException.class);

            // Tenant resolution & ownership validation
            assertThat(realSupport.resolveTenantId(s)).isEqualTo(1L);
            FileUploadState noTenant = baseLegacyState("cid-nt");
            noTenant.setTenantId(null);
            TenantContext.setTenantId(2L);
            try {
                assertThat(realSupport.resolveTenantId(noTenant)).isEqualTo(2L);
                assertThatThrownBy(() -> realSupport.validateUploadOwnership(1L, s, "cid-util"))
                        .isInstanceOf(GeneralException.class);
                TenantContext.setTenantId(1L);
                assertThatThrownBy(() -> realSupport.validateUploadOwnership(999L, s, "cid-util"))
                        .isInstanceOf(GeneralException.class);
                s.setUserId(null);
                assertThatThrownBy(() -> realSupport.validateUploadOwnership(1L, s, "cid-util"))
                        .isInstanceOf(GeneralException.class);
                s.setUserId(1L);
                realSupport.validateUploadOwnership(1L, s, "cid-util");
            } finally {
                TenantContext.clear();
            }

            // Progress, chunk index, and filename validation
            FileUploadState zeroChunks = new FileUploadState(1L, "empty.txt", 0L, "text/plain", "cid-0", 1024, 0, null);
            assertThat(realSupport.calculateProgressInfo(zeroChunks).totalProgress()).isEqualTo(100);
            assertThat(realSupport.calculateProgressInfo(s).totalChunks()).isEqualTo(1);
            assertThat(realSupport.isValidChunkNumber(0, 0)).isTrue();
            assertThat(realSupport.isValidChunkNumber(1, 0)).isFalse();
            assertThat(realSupport.isValidChunkNumber(-1, 2)).isFalse();
            assertThat(realSupport.isValidChunkNumber(2, 2)).isFalse();
            assertThat(realSupport.isValidChunkNumber(1, 2)).isTrue();

            assertThat(realSupport.isValidFileName(null)).isFalse();
            assertThat(realSupport.isValidFileName("   ")).isFalse();
            assertThat(realSupport.isValidFileName("a/b")).isFalse();
            assertThat(realSupport.isValidFileName("a\\b")).isFalse();
            assertThat(realSupport.isValidFileName("bad\u0001.txt")).isFalse();
            assertThat(realSupport.isValidFileName("bad\u202E.txt")).isFalse();
            assertThat(realSupport.isValidFileName("trailing.")).isFalse();
            assertThat(realSupport.isValidFileName("trailing ")).isFalse();
            assertThat(realSupport.isValidFileName("CON")).isFalse();
            assertThat(realSupport.isValidFileName("LPT1")).isFalse();
            assertThat(realSupport.isValidFileName("valid_file-1.txt")).isTrue();

            // Hash computation & Base64Url canonical SHA-256 + collectCipherFileHashes + requireContentHash
            Path chunkFile = Files.writeString(tempDir.resolve("chunk0.bin"), "chunk-data");
            String chunkB64 = realSupport.calculateChunkHashBase64(chunkFile);
            String multiB64 = realSupport.calculateMultipartHashBase64(
                    new MockMultipartFile("file", "chunk0.bin", "application/octet-stream",
                            "chunk-data".getBytes(StandardCharsets.UTF_8)));
            assertThat(chunkB64).isEqualTo(multiB64);
            assertThat(realSupport.canonicalSha256FromBase64Url(chunkB64)).startsWith("sha256:");
            assertThatThrownBy(() -> realSupport.canonicalSha256FromBase64Url(null)).isInstanceOf(GeneralException.class);
            assertThatThrownBy(() -> realSupport.canonicalSha256FromBase64Url("x".repeat(130))).isInstanceOf(GeneralException.class);
            assertThatThrownBy(() -> realSupport.canonicalSha256FromBase64Url("!!!")).isInstanceOf(GeneralException.class);
            assertThatThrownBy(() -> realSupport.canonicalSha256FromBase64Url(
                    Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[]{1, 2, 3})))
                    .isInstanceOf(GeneralException.class);

            when(redisStateManager.getState("cid-missing")).thenReturn(null);
            assertThat(realSupport.collectProcessedFiles("suid-nonexistent", "cid-missing")).isEmpty();
            FileUploadState missingChunkState = baseLegacyState("cid-misschunk");
            when(redisStateManager.getState("cid-misschunk")).thenReturn(missingChunkState);
            assertThat(realSupport.collectProcessedFiles("suid-nonexistent", "cid-misschunk")).isNull();

            assertThat(realSupport.collectCipherFileHashes(s, null)).isNull();
            assertThat(realSupport.collectCipherFileHashes(s, List.of())).isNull();
            assertThat(realSupport.collectCipherFileHashes(s, List.of(tempDir.resolve("absent").toFile()))).isNull();
            assertThat(realSupport.collectCipherFileHashes(s, List.of(chunkFile.toFile()))).hasSize(1);

            assertThatThrownBy(() -> realSupport.requireContentHash(null)).isInstanceOf(GeneralException.class);
            assertThatThrownBy(() -> realSupport.requireContentHash("x".repeat(130))).isInstanceOf(GeneralException.class);
            assertThatThrownBy(() -> realSupport.requireContentHash("sha256:bad")).isInstanceOf(GeneralException.class);
            assertThat(realSupport.requireContentHash("SHA256:" + "A".repeat(64))).isEqualTo("sha256:" + "a".repeat(64));

            // markUploadTargetFailed, cleanupLegacyTemporaryFilesStrict, and finalization locks
            FileUploadState tgt = baseLegacyState("cid-tgt");
            assertThat(realSupport.markUploadTargetFailed(1L, tgt)).isFalse();
            tgt.setTargetFileId(88L);
            when(fileService.markFileUploadFailed(1L, 88L)).thenReturn(true);
            assertThat(realSupport.markUploadTargetFailed(1L, tgt)).isTrue();
            tgt.setPreparedFileId(55L);
            when(fileService.markFileUploadFailed(1L, 55L)).thenReturn(true);
            assertThat(realSupport.markUploadTargetFailed(1L, tgt)).isTrue();

            assertThatThrownBy(() -> realSupport.cleanupLegacyTemporaryFilesStrict(null))
                    .isInstanceOf(java.io.IOException.class);
            assertThatThrownBy(() -> realSupport.cleanupLegacyTemporaryFilesStrict(tgt))
                    .isInstanceOf(java.io.IOException.class);
            realSupport.setBaseDirectories(tempDir.resolve("uploads"), tempDir.resolve("processed"));
            Path upTmp = Files.createDirectories(tempDir.resolve("uploads").resolve("up-tmp"));
            Path procTmp = Files.createDirectories(tempDir.resolve("processed").resolve("proc-tmp"));
            tgt.setUploadTempPath(upTmp.toString());
            tgt.setProcessedTempPath(procTmp.toString());
            realSupport.cleanupLegacyTemporaryFilesStrict(tgt);
            assertThat(Files.exists(upTmp)).isFalse();
            assertThat(Files.exists(procTmp)).isFalse();

            RLock finLock = mock(RLock.class);
            when(redissonClient.getLock(UploadSessionSupport.UPLOAD_FINALIZATION_LOCK_KEY_PREFIX + "cid-lk"))
                    .thenReturn(finLock);
            when(finLock.tryLock()).thenReturn(true, false);
            assertThat(realSupport.acquireUploadFinalizationLock("cid-lk")).isSameAs(finLock);
            assertThatThrownBy(() -> realSupport.acquireUploadFinalizationLock("cid-lk"))
                    .isInstanceOf(RetryableException.class);
            when(redissonClient.getLock(UploadSessionSupport.UPLOAD_FINALIZATION_LOCK_KEY_PREFIX + "cid-err"))
                    .thenThrow(new RuntimeException("down"));
            assertThatThrownBy(() -> realSupport.acquireUploadFinalizationLock("cid-err"))
                    .isInstanceOf(RetryableException.class);

            realSupport.releaseUploadFinalizationLock(null, "cid-lk");
            doThrow(new IllegalMonitorStateException("not owner")).doThrow(new RuntimeException("err")).when(finLock).unlock();
            realSupport.releaseUploadFinalizationLock(finLock, "cid-lk");
            realSupport.releaseUploadFinalizationLock(finLock, "cid-lk");

            RLock pfLock = mock(RLock.class);
            when(redissonClient.getLock(UploadSessionSupport.PREPARED_FILE_FINALIZATION_LOCK_KEY_PREFIX + 55L))
                    .thenReturn(pfLock);
            when(pfLock.tryLock(anyLong(), any(TimeUnit.class))).thenReturn(true, false)
                    .thenThrow(new InterruptedException("stop"));
            assertThat(realSupport.acquirePreparedFileFinalizationLock(55L)).isSameAs(pfLock);
            assertThatThrownBy(() -> realSupport.acquirePreparedFileFinalizationLock(55L))
                    .isInstanceOf(RetryableException.class);
            try {
                assertThatThrownBy(() -> realSupport.acquirePreparedFileFinalizationLock(55L))
                        .isInstanceOf(RetryableException.class);
            } finally {
                Thread.interrupted();
            }
            when(redissonClient.getLock(UploadSessionSupport.PREPARED_FILE_FINALIZATION_LOCK_KEY_PREFIX + 56L))
                    .thenThrow(new RuntimeException("down"));
            assertThatThrownBy(() -> realSupport.acquirePreparedFileFinalizationLock(56L))
                    .isInstanceOf(RetryableException.class);
            realSupport.releasePreparedFileFinalizationLock(null, 55L);
            realSupport.releasePreparedFileFinalizationLock(pfLock, 55L);
        }
    }

    @Nested
    @DisplayName("DirectUploadFinalizationService Recovery & Validation")
    class DirectFinalizationCoverageTests {

        @Test
        @DisplayName("recoverDirectChainResultAfterAttestationFailure & validateDirectStorageCompletion cover all outcomes")
        void directRecoveryAndValidationBranches() {
            DirectUploadFinalizationService finalService = new DirectUploadFinalizationService(
                    redisStateManager, fileService, quotaService, fileRemoteClient,
                    mock(ChunkManifestService.class), mockSupport);

            FileUploadState state = baseDirectState("cid-fin");
            state.setPreparedFileId(55L);
            state.setContentHash("sha256:" + "a".repeat(64));
            state.setDirectUploadParts(List.of(new FileUploadState.DirectUploadPartState(
                    0, 1024L, "sha256:" + "a".repeat(64), "sha256:" + "a".repeat(64),
                    "SHA-256", "http://u", 1000L, "p/0", "stg", "fin", "node1")));
            RuntimeException rootCause = new RuntimeException("chain timeout");

            // 1. Persisted SUCCESS -> recoverDirectSuccessCheckpoint returns StoreFileResponse
            File successRow = new File().setId(55L).setUid(1L).setTenantId(1L)
                    .setStatus(FileUploadStatus.SUCCESS.getCode())
                    .setFileName("doc.txt").setFileSize(1024L)
                    .setFileHash("fh-1").setTransactionHash("tx-1").setContentHash("sha256:" + "a".repeat(64));
            when(fileService.getById(55L)).thenReturn(successRow);
            when(mockSupport.requireContentHash(any())).thenAnswer(i -> i.getArgument(0));
            StoreFileResponse recovered = ReflectionTestUtils.invokeMethod(
                    finalService, "recoverDirectChainResultAfterAttestationFailure",
                    1L, state, List.of(), "{}", rootCause);
            assertThat(recovered.fileHash()).isEqualTo("fh-1");

            // 2. PREPARE + CLAIMED -> RetryableException
            File prepareRow = new File().setId(55L).setUid(1L).setTenantId(1L)
                    .setStatus(FileUploadStatus.PREPARE.getCode())
                    .setFileName("doc.txt").setFileSize(1024L);
            when(fileService.getById(55L)).thenReturn(prepareRow);
            when(fileService.getFinalizationRecoveryPhase(1L, 55L))
                    .thenReturn(FileService.FinalizationRecoveryPhase.CLAIMED)
                    .thenReturn(FileService.FinalizationRecoveryPhase.CHAIN_ATTESTING)
                    .thenReturn(FileService.FinalizationRecoveryPhase.CHAIN_ATTESTED)
                    .thenReturn(FileService.FinalizationRecoveryPhase.CHAIN_ATTESTED);

            assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(
                    finalService, "recoverDirectChainResultAfterAttestationFailure",
                    1L, state, List.of(), "{}", rootCause))
                    .isInstanceOf(RetryableException.class);

            assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(
                    finalService, "recoverDirectChainResultAfterAttestationFailure",
                    1L, state, List.of(), "{}", rootCause))
                    .isInstanceOf(GeneralException.class);

            when(fileService.attestDirectUploadedFile(any(), any(), any(), any(), any(), any()))
                    .thenReturn(new StoreFileResponse("tx-2", "fh-2"))
                    .thenReturn(null);
            StoreFileResponse attestedRec = ReflectionTestUtils.invokeMethod(
                    finalService, "recoverDirectChainResultAfterAttestationFailure",
                    1L, state, List.of(), "{}", rootCause);
            assertThat(attestedRec.transactionHash()).isEqualTo("tx-2");

            assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(
                    finalService, "recoverDirectChainResultAfterAttestationFailure",
                    1L, state, List.of(), "{}", rootCause))
                    .isInstanceOf(GeneralException.class);

            // 3. validateDirectStorageCompletion negative checks
            assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(
                    finalService, "validateDirectStorageCompletion",
                    "cid-fin", state, Map.of(), null))
                    .isInstanceOf(GeneralException.class);
        }

        @Test
        @DisplayName("DirectUploadFinalizationService identity, stored file, part indexing, and manifest validation guards")
        void directHelperValidationAndManifestResolutionBranches() {
            ChunkManifestService manifestService = mock(ChunkManifestService.class);
            DirectUploadFinalizationService finalService = new DirectUploadFinalizationService(
                    redisStateManager, fileService, quotaService, fileRemoteClient,
                    manifestService, realSupport);

            String hashA = "sha256:" + "a".repeat(64);
            FileUploadState state = baseDirectState("cid-helper");
            state.setPreparedFileId(55L);
            state.setContentHash(hashA);
            state.setDirectUploadParts(List.of(new FileUploadState.DirectUploadPartState(
                    0, 1024L, hashA, hashA, "SHA-256", "https://u", 1000L, "p/0", "stg", "fin", "node1")));

            // indexTrustedDirectParts invalid & valid
            FileUploadState badParts = baseDirectState("cid-bp");
            badParts.setDirectUploadParts(null);
            assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(finalService, "indexTrustedDirectParts", badParts))
                    .isInstanceOf(GeneralException.class);
            badParts.setDirectUploadParts(List.of(new FileUploadState.DirectUploadPartState(
                    5, 1024L, hashA, hashA, "SHA-256", "https://u", 1000L, "p/0", "stg", "fin", "node1")));
            assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(finalService, "indexTrustedDirectParts", badParts))
                    .isInstanceOf(GeneralException.class);
            assertThat((Map<?, ?>) ReflectionTestUtils.invokeMethod(finalService, "indexTrustedDirectParts", state)).hasSize(1);

            // validateDirectFileIdentity branches
            assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(
                    finalService, "validateDirectFileIdentity", state, null, 1L))
                    .isInstanceOf(GeneralException.class);
            assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(
                    finalService, "validateDirectFileIdentity", state, new File().setId(99L), 1L))
                    .isInstanceOf(GeneralException.class);
            assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(
                    finalService, "validateDirectFileIdentity", state,
                    new File().setId(55L).setUid(1L).setTenantId(1L).setFileName("doc.txt").setFileSize(2048L), 1L))
                    .isInstanceOf(GeneralException.class);

            // requireDirectSuccessEvidence branches
            state.setDirectFileHash("fh-1");
            state.setDirectTransactionHash("tx-1");
            assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(
                    finalService, "requireDirectSuccessEvidence", state,
                    new File().setId(55L).setContentHash(hashA).setFileHash("fh-other").setTransactionHash("tx-1")))
                    .isInstanceOf(GeneralException.class);
            ReflectionTestUtils.invokeMethod(
                    finalService, "requireDirectSuccessEvidence", state,
                    new File().setId(55L).setContentHash(hashA).setFileHash("fh-1").setTransactionHash("tx-1"));

            // validateDirectStoredFile branches
            File validStored = new File().setId(55L).setUid(1L).setTenantId(1L).setFileName("doc.txt")
                    .setFileSize(1024L).setStatus(FileUploadStatus.SUCCESS.getCode())
                    .setFileHash("fh-1").setTransactionHash("tx-1").setContentHash(hashA);
            assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(
                    finalService, "validateDirectStoredFile", state, validStored, 1L, new StoreFileResponse("tx-2", "fh-1")))
                    .isInstanceOf(GeneralException.class);
            ReflectionTestUtils.invokeMethod(
                    finalService, "validateDirectStoredFile", state, validStored, 1L, new StoreFileResponse("tx-1", "fh-1"));

            // resolveDirectManifest branches
            List<DirectMultipartCompletedPartVO> completed = List.of(
                    new DirectMultipartCompletedPartVO(0, "p/0", 1024L, "etag-0", hashA, hashA, "SHA-256"));
            when(manifestService.calculateManifestHash(any())).thenReturn("", "mh-1", "mh-1");
            assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(
                    finalService, "resolveDirectManifest", 1L, state, validStored, completed))
                    .isInstanceOf(GeneralException.class);

            state.setDirectManifestHash("mh-1");
            ChunkManifestView mismatchedManifest = new ChunkManifestView(
                    1L, 55L, 1, "schema", "fh-1", "mh-other", "SHA-256", 1024L, 1, 1024L, null, "NONE", "S3", List.of());
            ChunkManifestView matchingManifest = new ChunkManifestView(
                    1L, 55L, 1, "schema", "fh-1", "mh-1", "SHA-256", 1024L, 1, 1024L, null, "NONE", "S3", List.of());
            when(manifestService.findActiveManifest(1L, 55L)).thenReturn(Optional.of(mismatchedManifest), Optional.empty());
            when(manifestService.saveManifest(eq(1L), eq(55L), any())).thenReturn(matchingManifest);

            assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(
                    finalService, "resolveDirectManifest", 1L, state, validStored, completed))
                    .isInstanceOf(GeneralException.class);
            ChunkManifestView resolved = ReflectionTestUtils.invokeMethod(
                    finalService, "resolveDirectManifest", 1L, state, validStored, completed);
            assertThat(resolved.manifestHash()).isEqualTo("mh-1");
        }

        @Test
        @DisplayName("DirectUploadFinalizationService covers lock reservation, fileParam, stored file, and chain checkpoint guards")
        void directReservationAndChainCheckpointBranches() {
            ChunkManifestService manifestService = mock(ChunkManifestService.class);
            DirectUploadFinalizationService finalService = new DirectUploadFinalizationService(
                    redisStateManager, fileService, quotaService, fileRemoteClient,
                    manifestService, mockSupport);

            String hashA = "sha256:" + "a".repeat(64);
            FileUploadState s = baseDirectState("cid-rsv");
            s.setStartTime(1000L);
            s.setContentHash(hashA);
            RLock quotaLock = mock(RLock.class);
            RLock preparedLock = mock(RLock.class);
            when(mockSupport.resolveTenantId(s)).thenReturn(1L);
            when(mockSupport.acquireQuotaCompletionLock(1L)).thenReturn(quotaLock);
            when(mockSupport.requireLatestUploadState(1L, "cid-rsv", s)).thenReturn(s);
            when(mockSupport.requirePreparedFileId(s)).thenReturn(55L);
            when(mockSupport.acquirePreparedFileFinalizationLock(55L)).thenReturn(preparedLock);

            // 1. Not a direct upload session -> throws GeneralException and releases both locks
            s.setDirectUpload(false);
            assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(
                    finalService, "reserveDirectQuotaPrepareAndAcquireFileLock", 1L, s))
                    .isInstanceOf(GeneralException.class);
            verify(mockSupport).releasePreparedFileFinalizationLock(null, null);
            verify(mockSupport).releaseQuotaCompletionLock(quotaLock, 1L);

            // 2. Existing prepareStored=true direct session -> succeeds
            s.setDirectUpload(true);
            s.setPrepareStored(true);
            Object reservation = ReflectionTestUtils.invokeMethod(
                    finalService, "reserveDirectQuotaPrepareAndAcquireFileLock", 1L, s);
            assertThat(reservation).isNotNull();

            // 3. New ID allocation branch (preparedFileId == null)
            s.setPrepareStored(false);
            s.setPreparedFileId(null);
            s.setTargetFileId(77L);
            File preparedRow = new File().setId(77L).setUid(1L).setTenantId(1L)
                    .setFileName("doc.txt").setFileSize(1024L).setStatus(FileUploadStatus.PREPARE.getCode());
            when(mockSupport.acquirePreparedFileFinalizationLock(77L)).thenReturn(preparedLock);
            when(fileService.prepareStoreFileWithStableId(1L, 77L, 77L, "doc.txt", 1024L))
                    .thenReturn(preparedRow);
            Object allocated = ReflectionTestUtils.invokeMethod(
                    finalService, "reserveDirectQuotaPrepareAndAcquireFileLock", 1L, s);
            assertThat(allocated).isNotNull();

            // 4. requireLatestPreparedCompletionState & generateDirectUploadFileParam
            s.setPreparedFileId(55L);
            s.setPrepareStored(false);
            assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(
                    finalService, "requireLatestPreparedCompletionState", 1L, "cid-rsv", s, 55L))
                    .isInstanceOf(GeneralException.class);
            s.setPrepareStored(true);
            assertThat((FileUploadState) ReflectionTestUtils.invokeMethod(
                    finalService, "requireLatestPreparedCompletionState", 1L, "cid-rsv", s, 55L))
                    .isSameAs(s);

            when(mockSupport.requireContentHash(hashA)).thenReturn(hashA);
            String paramJson = ReflectionTestUtils.invokeMethod(finalService, "generateDirectUploadFileParam", s);
            assertThat(paramJson).contains("DIRECT_MULTIPART");

            // 5. resolveDirectChainCheckpoint edge cases
            List<DirectMultipartCompletedPartVO> completed = List.of(
                    new DirectMultipartCompletedPartVO(0, "p/0", 1024L, "etag", hashA, hashA, "SHA-256"));
            s.setDirectFileHash("fh-1");
            s.setDirectTransactionHash(null);
            assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(
                    finalService, "resolveDirectChainCheckpoint", 1L, s, completed, "{}"))
                    .isInstanceOf(GeneralException.class);

            s.setDirectTransactionHash("tx-1");
            s.setDirectFinalizationStage("UNKNOWN_STAGE");
            assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(
                    finalService, "resolveDirectChainCheckpoint", 1L, s, completed, "{}"))
                    .isInstanceOf(GeneralException.class);

            s.setDirectFinalizationStage(UploadSessionSupport.DIRECT_STAGE_CHAIN_ATTESTED);
            StoreFileResponse cached = ReflectionTestUtils.invokeMethod(
                    finalService, "resolveDirectChainCheckpoint", 1L, s, completed, "{}");
            assertThat(cached.fileHash()).isEqualTo("fh-1");

            s.setDirectFileHash(null);
            s.setDirectTransactionHash(null);
            s.setDirectFinalizationStage(UploadSessionSupport.DIRECT_STAGE_FILE_STORED);
            assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(
                    finalService, "resolveDirectChainCheckpoint", 1L, s, completed, "{}"))
                    .isInstanceOf(GeneralException.class);

            s.setDirectFinalizationStage(UploadSessionSupport.DIRECT_STAGE_PREPARE_STORED);
            when(fileService.attestDirectUploadedFile(1L, 55L, "doc.txt", completed, "{}", "cid-rsv"))
                    .thenReturn(null, new StoreFileResponse("tx-new", "fh-new"));
            assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(
                    finalService, "resolveDirectChainCheckpoint", 1L, s, completed, "{}"))
                    .isInstanceOf(GeneralException.class);
            verify(mockSupport).retainFinalizationForManualReconciliation(eq(s), anyString());

            // 6. resolveDirectStoredFile for missing preparedFileId, non-PREPARE/SUCCESS, and normal PREPARE
            s.setPreparedFileId(null);
            assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(
                    finalService, "resolveDirectStoredFile", 1L, s, completed, "{}"))
                    .isInstanceOf(GeneralException.class);

            s.setTargetFileId(null);
            s.setPreparedFileId(55L);
            File failRow = new File().setId(55L).setUid(1L).setTenantId(1L)
                    .setFileName("doc.txt").setFileSize(1024L).setStatus(FileUploadStatus.FAIL.getCode());
            File prepRow = new File().setId(55L).setUid(1L).setTenantId(1L)
                    .setFileName("doc.txt").setFileSize(1024L).setStatus(FileUploadStatus.PREPARE.getCode());
            File doneRow = new File().setId(55L).setUid(1L).setTenantId(1L)
                    .setFileName("doc.txt").setFileSize(1024L).setStatus(FileUploadStatus.SUCCESS.getCode())
                    .setFileHash("fh-new").setTransactionHash("tx-new").setContentHash(hashA);
            when(fileService.getById(55L)).thenReturn(failRow, prepRow);
            assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(
                    finalService, "resolveDirectStoredFile", 1L, s, completed, "{}"))
                    .isInstanceOf(GeneralException.class);

            when(fileService.persistDirectUploadedFile(1L, 55L, "doc.txt", 1024L, "{}",
                    new StoreFileResponse("tx-new", "fh-new"), "cid-rsv")).thenReturn(doneRow);
            cn.flying.dao.dto.File stored = ReflectionTestUtils.invokeMethod(
                    finalService, "resolveDirectStoredFile", 1L, s, completed, "{}");
            assertThat(stored.getFileHash()).isEqualTo("fh-new");
        }
    }
}
