package cn.flying.service.upload;

import cn.flying.common.constant.ResultEnum;
import cn.flying.common.exception.GeneralException;
import cn.flying.common.exception.RetryableException;
import cn.flying.common.tenant.TenantContext;
import cn.flying.dao.vo.file.FileUploadState;
import cn.flying.dao.vo.file.FileUploadStatusVO;
import cn.flying.dao.vo.file.ProgressVO;
import cn.flying.dao.vo.file.ResumeUploadVO;
import cn.flying.dao.vo.file.StartUploadVO;
import org.redisson.api.RLock;
import cn.flying.service.assistant.FileUploadRedisStateManager;
import cn.flying.service.encryption.EncryptionProperties;
import cn.flying.service.encryption.EncryptionStrategyFactory;
import cn.flying.service.encryption.FramedAeadWriter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import cn.flying.common.event.FileStorageEvent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Targeted unit tests for {@link LegacyChunkUploadService} covering chunk upload,
 * idempotent duplicate handling, failure cleanup, progress reporting, and completion guards.
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("Legacy Chunk Upload Collaborator Coverage Tests")
class LegacyChunkUploadCoverageTest {

    @Mock
    private FileUploadRedisStateManager redisStateManager;
    @Mock
    private EncryptionStrategyFactory encryptionStrategyFactory;
    @Mock
    private FramedAeadWriter framedAeadWriter;
    @Mock
    private UploadSessionSupport support;
    @Mock
    private DirectUploadFinalizationService directUploadFinalizationService;
    @Mock
    private UploadCleanupRecoveryService cleanupRecoveryService;
    @Mock
    private ApplicationEventPublisher eventPublisher;

    private LegacyChunkUploadService service;
    private SimpleMeterRegistry meterRegistry;

    @TempDir
    Path tempDir;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        meterRegistry = new SimpleMeterRegistry();
        service = new LegacyChunkUploadService(
                redisStateManager,
                encryptionStrategyFactory,
                framedAeadWriter,
                support,
                directUploadFinalizationService,
                cleanupRecoveryService);
        ReflectionTestUtils.setField(service, "directMeterRegistry", meterRegistry);
        ReflectionTestUtils.setField(service, "legacyProxyEnabled", true);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    private FileUploadState buildState(String clientId, int totalChunks, long fileSize, int chunkSize) {
        FileUploadState state = new FileUploadState(1L, "sample.txt", fileSize, "text/plain", clientId, chunkSize, totalChunks, null);
        state.setTenantId(1L);
        state.setSuid("suid-1");
        state.setRecoverySchemaVersion(UploadSessionSupport.CURRENT_RECOVERY_SCHEMA_VERSION);
        return state;
    }

    private String sha256Base64Url(byte[] bytes) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
    }

    @Test
    @DisplayName("uploadChunk writes fresh raw chunk atomically and cleans up only when evidence absent")
    void uploadFreshChunkSuccessAndRedisCommitFailure() throws Exception {
        byte[] data = "hello-chunk-bytes".getBytes(StandardCharsets.UTF_8);
        Path chunkPath = tempDir.resolve("chunk_0");
        Path processedPath = tempDir.resolve("proc_0");
        MockMultipartFile mpFile = new MockMultipartFile("file", "sample.txt", "text/plain", data);
        FileUploadState state = buildState("cid-1", 1, data.length, data.length);

        when(redisStateManager.getState("cid-1")).thenReturn(state, (FileUploadState) null);
        when(support.isValidChunkNumber(0, 1)).thenReturn(true);
        when(support.expectedChunkSize(state, 0)).thenReturn((long) data.length);
        when(support.getChunkUploadPath(anyString(), eq("cid-1"), eq(0))).thenReturn(chunkPath);
        when(redisStateManager.addUploadedChunkWithHash(eq("cid-1"), eq(0), anyString())).thenReturn(true);

        Executor noopExec = r -> {};
        service.uploadChunk(1L, "cid-1", 0, mpFile, noopExec);
        assertThat(Files.exists(chunkPath)).isTrue();

        // Duplicate chunk: hash mismatch -> GeneralException
        state.getUploadedChunks().add(0);
        state.getChunkHashes().put("chunk_0", "wrong-hash");
        when(redisStateManager.getState("cid-1")).thenReturn(state);
        when(support.calculateMultipartHashBase64(mpFile)).thenReturn(sha256Base64Url(data));
        assertThatThrownBy(() -> service.uploadChunk(1L, "cid-1", 0, mpFile, noopExec))
                .isInstanceOf(RuntimeException.class)
                .hasCauseInstanceOf(GeneralException.class)
                .satisfies(ex -> assertThat(((GeneralException) ex.getCause()).getData())
                        .isEqualTo("同一分片重复上传内容与既有哈希不一致"));

        // Processed chunk idempotent return
        state.getChunkHashes().put("chunk_0", sha256Base64Url(data));
        state.getProcessedChunks().add(0);
        state.getKeys().put(0, new byte[]{1, 2, 3});
        Files.write(processedPath, new byte[]{9});
        when(support.getChunkProcessedPath(anyString(), eq("cid-1"), eq(0))).thenReturn(processedPath);
        service.uploadChunk(1L, "cid-1", 0, mpFile, noopExec);

        // Fresh chunk where Redis evidence commit fails -> tryDelete removes raw chunk
        Path chunk1 = tempDir.resolve("chunk_1");
        FileUploadState s2 = buildState("cid-2", 1, data.length, data.length);
        when(redisStateManager.getState("cid-2")).thenReturn(s2, s2);
        when(support.expectedChunkSize(s2, 0)).thenReturn((long) data.length);
        when(support.getChunkUploadPath(anyString(), eq("cid-2"), eq(0))).thenReturn(chunk1);
        when(redisStateManager.addUploadedChunkWithHash(eq("cid-2"), eq(0), anyString())).thenReturn(false);

        assertThatThrownBy(() -> service.uploadChunk(1L, "cid-2", 0, mpFile, noopExec))
                .isInstanceOf(RuntimeException.class);
        verify(support).tryDelete(chunk1);
    }

    @Test
    @DisplayName("getUploadProgress returns completed, paused, processing, uploading, and pending states")
    void getUploadProgressStates() {
        FileUploadState state = buildState("cid-p", 2, 200L, 100);
        when(redisStateManager.getState("cid-p")).thenReturn(state);

        when(support.calculateProgressInfo(state))
                .thenReturn(new UploadSessionSupport.ProgressInfo(2, 0, 0, 0, 0, 0))
                .thenReturn(new UploadSessionSupport.ProgressInfo(2, 1, 0, 50, 0, 25))
                .thenReturn(new UploadSessionSupport.ProgressInfo(2, 2, 1, 100, 50, 75))
                .thenReturn(new UploadSessionSupport.ProgressInfo(2, 2, 2, 100, 100, 100));

        assertThat(service.getUploadProgress(1L, "cid-p").getStatus()).isEqualTo("pending");
        assertThat(service.getUploadProgress(1L, "cid-p").getStatus()).isEqualTo("uploading");
        assertThat(service.getUploadProgress(1L, "cid-p").getStatus()).isEqualTo("processing");
        assertThat(service.getUploadProgress(1L, "cid-p").getStatus()).isEqualTo("completed");

        when(redisStateManager.isSessionPaused("cid-p")).thenReturn(true);
        when(support.calculateProgressInfo(state))
                .thenReturn(new UploadSessionSupport.ProgressInfo(2, 1, 0, 50, 0, 25));
        ProgressVO paused = service.getUploadProgress(1L, "cid-p");
        assertThat(paused.getStatus()).isEqualTo("paused");
    }

    @Test
    @DisplayName("startUpload resumes explicit clientId or mismatched key and completeUpload handles missing chunks & null publisher")
    void startUploadAndCompleteUploadGuards() throws Exception {
        FileUploadState existing = buildState("cid-res", 1, 100L, 100);
        EncryptionProperties encProps = new EncryptionProperties();

        when(support.isValidFileName("sample.txt")).thenReturn(true);
        when(support.isSessionTargetMatched(existing, null)).thenReturn(true);
        when(redisStateManager.getState("cid-res")).thenReturn(existing);

        StartUploadVO resumed = service.startUpload(
                1L, "sample.txt", 100L, "text/plain", "cid-res", 100, 1, null, encProps);
        assertThat(resumed.isResumed()).isTrue();
        assertThat(resumed.getClientId()).isEqualTo("cid-res");

        // completeUpload: processed < expected -> RetryableException
        FileUploadState inc = buildState("cid-inc", 1, 100L, 100);
        inc.getUploadedChunks().add(0);
        inc.getChunkHashes().put("chunk_0", "hash0");
        when(redisStateManager.getState("cid-inc")).thenReturn(inc);
        when(support.requireLatestUploadState(1L, "cid-inc", inc)).thenReturn(inc);
        when(support.getChunkUploadPath(anyString(), eq("cid-inc"), eq(0)))
                .thenReturn(tempDir.resolve("missing_raw"));

        assertThatThrownBy(() -> service.completeUpload(1L, "cid-inc", r -> {}, eventPublisher, this))
                .isInstanceOf(GeneralException.class)
                .extracting(e -> ((GeneralException) e).getResultEnum())
                .isEqualTo(ResultEnum.FILE_RECORD_ERROR);

        // Framed v2 verification + null eventPublisher fail
        FileUploadState framedState = buildState("cid-v2", 1, 5L, 5);
        framedState.getProcessedChunks().add(0);
        framedState.getChunkHashes().put("chunk_0", "47DEQpj8HBSa-_TImW-5JCeuQeRkm5NMpJWZG3hSuFU");
        framedState.setEncryptionAlgorithmSuite("FRAMED_AEAD_V2");
        framedState.setFileDataKey(new byte[32]);
        framedState.setFileNonce(new byte[12]);
        framedState.setFramePlainSize(1024);

        when(redisStateManager.getState("cid-v2")).thenReturn(framedState);
        when(support.requireLatestUploadState(1L, "cid-v2", framedState)).thenReturn(framedState);
        when(directUploadFinalizationService.requireLatestCompletionState(1L, "cid-v2", framedState, 1))
                .thenReturn(framedState);
        when(support.isFramedV2(framedState)).thenReturn(true);
        when(support.getChunkProcessedPath(anyString(), eq("cid-v2"), eq(0)))
                .thenReturn(tempDir.resolve("v2_proc_0"));
        Path v2Raw = tempDir.resolve("v2_raw_0");
        Files.writeString(v2Raw, "hello");
        when(support.getChunkUploadPath(anyString(), eq("cid-v2"), eq(0))).thenReturn(v2Raw);
        when(framedAeadWriter.verify(any(), any(), any(), eq(0), eq(1), eq(1024)))
                .thenReturn(new FramedAeadWriter.WriteResult(
                        5L, 10L, 1,
                        "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
                        "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"));
        when(support.expectedChunkSize(framedState, 0)).thenReturn(5L);
        when(support.canonicalSha256FromBase64Url(anyString()))
                .thenReturn("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855");
        when(support.getUploadSessionDir(anyString(), eq("cid-v2"))).thenReturn(tempDir.resolve("up_v2"));
        when(directUploadFinalizationService.reserveQuotaAndPrepareStoreFile(1L, framedState))
                .thenReturn(framedState);
        when(support.collectProcessedFiles(anyString(), eq("cid-v2")))
                .thenReturn(List.of(tempDir.resolve("v2_proc_0").toFile()));
        when(support.collectCipherFileHashes(eq(framedState), any()))
                .thenReturn(List.of("cipher-hash-0"));

        assertThatThrownBy(() -> service.completeUpload(1L, "cid-v2", r -> {}, null, this))
                .isInstanceOf(GeneralException.class)
                .hasMessage("事件发布器未初始化，文件存证中止");

        // Happy path completeUpload with non-null eventPublisher publishes FileStorageEvent
        service.completeUpload(1L, "cid-v2", r -> {}, eventPublisher, this);
        verify(eventPublisher).publishEvent(any(FileStorageEvent.class));
        verify(redisStateManager).markCompleted(eq("cid-v2"), anyString(), eq(300L));
    }

    @Test
    @DisplayName("startUpload input validation, implicit resume mismatch, and appendKeyToFile edges")
    void startUploadValidationAndAppendKeyToFileEdges() throws Exception {
        EncryptionProperties encProps = new EncryptionProperties();
        when(support.isValidFileName("bad/name")).thenReturn(false);
        assertThatThrownBy(() -> service.startUpload(1L, "bad/name", 10L, "text/plain", null, 10, 1, null, encProps))
                .isInstanceOf(GeneralException.class);

        when(support.isValidFileName("ok.txt")).thenReturn(true);
        assertThatThrownBy(() -> service.startUpload(1L, "ok.txt", 0L, "text/plain", null, 10, 1, null, encProps))
                .isInstanceOf(GeneralException.class);
        assertThatThrownBy(() -> service.startUpload(1L, "ok.txt", 100L, "text/plain", null, 0, 1, null, encProps))
                .isInstanceOf(GeneralException.class);

        // appendKeyToFile branches (missing file, empty key, fresh append, idempotent re-append)
        Path processedFile = tempDir.resolve("enc_0");
        assertThatThrownBy(() -> service.appendKeyToFile(processedFile, new byte[]{1}, "plainH", 0))
                .isInstanceOf(java.io.FileNotFoundException.class);
        Files.writeString(processedFile, "cipherbody" + UploadSessionSupport.HASH_SEPARATOR + "plainH");
        assertThatThrownBy(() -> service.appendKeyToFile(processedFile, new byte[0], "plainH", 0))
                .isInstanceOf(java.io.IOException.class);

        byte[] nextKey = "next-secret-key".getBytes(StandardCharsets.UTF_8);
        service.appendKeyToFile(processedFile, nextKey, "plainH", 0);
        // Second call hits hasExactNextKeyMetadata -> readFileTail + skips rewrite
        service.appendKeyToFile(processedFile, nextKey, "plainH", 0);
        assertThat(Files.readString(processedFile)).contains(UploadSessionSupport.KEY_SEPARATOR);
    }

    @Test
    @DisplayName("LegacyChunkUploadService guards chunk size, absent-evidence cleanup, terminal pause, and finalization errors")
    void legacyFinalizationErrorRecoveryAndHelperGuards() throws Exception {
        FileUploadState s = new FileUploadState(1L, "doc.txt", 1024L, "text/plain", "cid-helper", 1024, 1, null);
        s.setSuid("suid-1");

        // validateUploadedChunkSize
        when(support.expectedChunkSize(s, 0)).thenReturn(0L, 1024L);
        assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(
                service, "validateUploadedChunkSize", s, 0, 1024L))
                .isInstanceOf(GeneralException.class);
        assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(
                service, "validateUploadedChunkSize", s, 0, 512L))
                .isInstanceOf(GeneralException.class);
        ReflectionTestUtils.invokeMethod(service, "validateUploadedChunkSize", s, 0, 1024L);

        // cleanupRawChunkOnlyWhenEvidenceAbsent
        Path dummyRaw = tempDir.resolve("raw_0");
        ReflectionTestUtils.invokeMethod(service, "cleanupRawChunkOnlyWhenEvidenceAbsent",
                "cid-helper", 0, dummyRaw, false, false);
        ReflectionTestUtils.invokeMethod(service, "cleanupRawChunkOnlyWhenEvidenceAbsent",
                "cid-helper", 0, dummyRaw, true, true);

        FileUploadState withEvidence = new FileUploadState(1L, "doc.txt", 1024L, "text/plain", "cid-helper", 1024, 1, null);
        withEvidence.getUploadedChunks().add(0);
        FileUploadState withoutEvidence = new FileUploadState(1L, "doc.txt", 1024L, "text/plain", "cid-helper", 1024, 1, null);
        when(redisStateManager.getState("cid-helper"))
                .thenReturn(withEvidence, withoutEvidence)
                .thenThrow(new RuntimeException("redis read error"));
        ReflectionTestUtils.invokeMethod(service, "cleanupRawChunkOnlyWhenEvidenceAbsent",
                "cid-helper", 0, dummyRaw, true, false);
        ReflectionTestUtils.invokeMethod(service, "cleanupRawChunkOnlyWhenEvidenceAbsent",
                "cid-helper", 0, dummyRaw, true, false);
        verify(support).tryDelete(dummyRaw);
        ReflectionTestUtils.invokeMethod(service, "cleanupRawChunkOnlyWhenEvidenceAbsent",
                "cid-helper", 0, dummyRaw, true, false);

        // cleanupFailedLegacyFinalization branches
        when(support.markUploadTargetFailed(1L, s)).thenReturn(false, true, true);
        ReflectionTestUtils.invokeMethod(service, "cleanupFailedLegacyFinalization", 1L, s, "suid-1");
        org.mockito.Mockito.doThrow(new java.io.IOException("disk busy"))
                .doNothing()
                .when(support).cleanupLegacyTemporaryFilesStrict(s);
        assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(
                service, "cleanupFailedLegacyFinalization", 1L, s, "suid-1"))
                .isInstanceOf(RetryableException.class);
        ReflectionTestUtils.invokeMethod(service, "cleanupFailedLegacyFinalization", 1L, s, "suid-1");
        verify(redisStateManager).removeSession("cid-helper", "suid-1");

        // rejectTerminalUploadPause branches
        when(support.isUploadSessionCompleted(s)).thenReturn(true, false, false);
        when(support.isManualReconciliationState(s)).thenReturn(true, false);
        assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(service, "rejectTerminalUploadPause", s))
                .isInstanceOf(GeneralException.class);
        assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(service, "rejectTerminalUploadPause", s))
                .isInstanceOf(GeneralException.class);
        ReflectionTestUtils.invokeMethod(service, "rejectTerminalUploadPause", s);

        // completeUploadWithFinalizationLock concurrency/recovery branches
        when(support.requireLatestUploadState(1L, "cid-helper", s)).thenReturn(s);
        when(support.isUploadSessionCompleted(s)).thenReturn(true, false, false, false);
        ReflectionTestUtils.invokeMethod(
                service, "completeUploadWithFinalizationLock",
                1L, "cid-helper", "suid-1", s, (Executor) Runnable::run, eventPublisher, this);
        verify(support).convergeCompletedSessionState(s, "suid-1");

        when(support.recoverLegacySuccessFinalization(1L, "suid-1", s)).thenReturn(true);
        ReflectionTestUtils.invokeMethod(
                service, "completeUploadWithFinalizationLock",
                1L, "cid-helper", "suid-1", s, (Executor) Runnable::run, eventPublisher, this);
    }

    @Test
    @DisplayName("pauseUpload, resumeUpload, checkFileStatus, initializeEncryptionState, and publishFileStorageEvent cover lifecycle paths")
    void pauseResumeStatusEncryptionAndEventPublishing() throws Exception {
        FileUploadState s = buildState("cid-life", 2, 200L, 100);
        RLock lock = mock(RLock.class);
        when(support.acquireUploadFinalizationLock("cid-life")).thenReturn(lock);
        when(redisStateManager.getState("cid-life")).thenReturn(null, s, s, s);
        assertThatThrownBy(() -> service.pauseUpload(1L, "cid-life")).isInstanceOf(GeneralException.class);

        when(support.requireLatestUploadState(1L, "cid-life", s)).thenReturn(s);
        when(redisStateManager.addPausedSession("cid-life")).thenReturn(
                FileUploadRedisStateManager.PauseTransitionResult.SESSION_NOT_FOUND,
                FileUploadRedisStateManager.PauseTransitionResult.TERMINAL,
                FileUploadRedisStateManager.PauseTransitionResult.PAUSED);
        assertThatThrownBy(() -> service.pauseUpload(1L, "cid-life")).isInstanceOf(GeneralException.class);
        assertThatThrownBy(() -> service.pauseUpload(1L, "cid-life")).isInstanceOf(GeneralException.class);
        service.pauseUpload(1L, "cid-life");

        // resumeUpload
        when(redisStateManager.getState("cid-miss")).thenReturn(null);
        assertThatThrownBy(() -> service.resumeUpload(1L, "cid-miss")).isInstanceOf(GeneralException.class);
        when(redisStateManager.removePausedSession("cid-life")).thenReturn(true);
        ResumeUploadVO resumed = service.resumeUpload(1L, "cid-life");
        assertThat(resumed.getTotalChunks()).isEqualTo(2);

        // checkFileStatus across PAUSED, PROCESSING_COMPLETE, UPLOADING, and missing
        assertThatThrownBy(() -> service.checkFileStatus(1L, "cid-miss")).isInstanceOf(GeneralException.class);
        when(redisStateManager.isSessionPaused("cid-life")).thenReturn(true, false, false);
        when(support.calculateProgressInfo(s)).thenReturn(
                new UploadSessionSupport.ProgressInfo(2, 1, 0, 50, 0, 25),
                new UploadSessionSupport.ProgressInfo(2, 2, 2, 100, 100, 100),
                new UploadSessionSupport.ProgressInfo(2, 1, 0, 50, 0, 25));
        assertThat(service.checkFileStatus(1L, "cid-life").getStatus()).isEqualTo("PAUSED");
        assertThat(service.checkFileStatus(1L, "cid-life").getStatus()).isEqualTo("PROCESSING_COMPLETE");
        assertThat(service.checkFileStatus(1L, "cid-life").getStatus()).isEqualTo("UPLOADING");

        // initializeEncryptionState branches
        assertThatThrownBy(() -> service.initializeEncryptionState(null, null)).isInstanceOf(GeneralException.class);
        FileUploadState enc = buildState("cid-enc", 1, 100L, 100);
        service.initializeEncryptionState(enc, null);
        assertThat(enc.getEncryptionFormatVersion()).isEqualTo(1);

        EncryptionProperties badSize = new EncryptionProperties();
        badSize.setWriterFormat(UploadSessionSupport.FRAMED_WRITER_FORMAT);
        badSize.setFramePlainSize(10);
        assertThatThrownBy(() -> service.initializeEncryptionState(enc, badSize)).isInstanceOf(GeneralException.class);

        EncryptionProperties framed = new EncryptionProperties();
        framed.setWriterFormat(UploadSessionSupport.FRAMED_WRITER_FORMAT);
        when(framedAeadWriter.generateFileDek()).thenReturn(new byte[32]);
        when(framedAeadWriter.generateFileNonce()).thenReturn(new byte[16]);
        service.initializeEncryptionState(enc, framed);
        assertThat(enc.getEncryptionFormatVersion()).isEqualTo(2);

        EncryptionProperties unknownFmt = new EncryptionProperties();
        unknownFmt.setWriterFormat("unknown-codec");
        assertThatThrownBy(() -> service.initializeEncryptionState(enc, unknownFmt)).isInstanceOf(GeneralException.class);

        // publishFileStorageEventAndMarkCompleted failure & post-publish Redis retryable failure
        when(support.generateFileParam(s)).thenReturn("{}");
        org.mockito.Mockito.doThrow(new RuntimeException("chain err"))
                .doNothing()
                .when(eventPublisher).publishEvent(any(FileStorageEvent.class));
        assertThatThrownBy(() -> service.publishFileStorageEventAndMarkCompleted(
                1L, "suid-1", s, List.of(), List.of(), eventPublisher, null))
                .isInstanceOf(RuntimeException.class);

        org.mockito.Mockito.doThrow(new java.io.IOException("tmp err"))
                .when(support).cleanupLegacyTemporaryFilesStrict(s);
        assertThatThrownBy(() -> service.publishFileStorageEventAndMarkCompleted(
                1L, "suid-1", s, List.of(), List.of(), eventPublisher, this))
                .isInstanceOf(RetryableException.class);

        // Legacy sunset block check: blocks new startUpload sessions while draining in-flight sessions
        ReflectionTestUtils.setField(service, "legacyProxyEnabled", false);
        assertThatThrownBy(() -> service.startUpload(1L, "a.txt", 10L, "text/plain", null, 10, 1, null, null))
                .isInstanceOf(GeneralException.class);
        assertThat(service.resumeUpload(1L, "cid-life").getTotalChunks()).isEqualTo(2);
        ReflectionTestUtils.setField(service, "legacyProxyEnabled", true);

        // completeUploadWithFinalizationLock failure & catch blocks
        FileUploadState fin = buildState("cid-fin-err", 1, 5L, 5);
        fin.setContentHash("sha256:" + "a".repeat(64));
        when(support.requireLatestUploadState(1L, "cid-fin-err", fin)).thenReturn(fin);

        // 1. Not all chunks processed -> requeue + RetryableException
        assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(
                service, "completeUploadWithFinalizationLock",
                1L, "cid-fin-err", "suid-1", fin, (Executor) Runnable::run, eventPublisher, this))
                .isInstanceOf(RetryableException.class);

        // 2. collectProcessedFiles null -> GeneralException; collectCipherFileHashes null -> GeneralException; size mismatch
        fin.getProcessedChunks().add(0);
        fin.getChunkHashes().put("chunk_0", "47DEQpj8HBSa-_TImW-5JCeuQeRkm5NMpJWZG3hSuFU");
        fin.setEncryptionAlgorithmSuite("FRAMED_AEAD_V2");
        fin.setFileDataKey(new byte[32]);
        fin.setFileNonce(new byte[16]);
        fin.setFramePlainSize(1024);
        when(directUploadFinalizationService.requireLatestCompletionState(1L, "cid-fin-err", fin, 1))
                .thenReturn(fin);
        when(support.isFramedV2(fin)).thenReturn(true);
        Path v2Raw = tempDir.resolve("fin_err_raw");
        Files.writeString(v2Raw, "hello");
        when(support.getChunkUploadPath("suid-1", "cid-fin-err", 0)).thenReturn(v2Raw);
        when(support.getChunkProcessedPath("suid-1", "cid-fin-err", 0)).thenReturn(tempDir.resolve("fin_err_proc"));
        when(framedAeadWriter.verify(any(), any(), any(), eq(0), eq(1), eq(1024)))
                .thenReturn(new FramedAeadWriter.WriteResult(
                        5L, 10L, 1,
                        "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
                        "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"));
        when(support.expectedChunkSize(fin, 0)).thenReturn(5L);
        when(support.canonicalSha256FromBase64Url(anyString()))
                .thenReturn("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855");
        when(support.getUploadSessionDir("suid-1", "cid-fin-err")).thenReturn(tempDir.resolve("fin_up_dir"));
        when(directUploadFinalizationService.reserveQuotaAndPrepareStoreFile(1L, fin))
                .thenReturn(fin, fin, fin)
                .thenThrow(new IllegalStateException("unexpected err"));
        when(support.collectProcessedFiles("suid-1", "cid-fin-err"))
                .thenReturn(null, List.of(new File("a")), List.of(new File("a")));
        when(support.collectCipherFileHashes(eq(fin), any()))
                .thenReturn(null, List.of("h1", "h2"));

        assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(
                service, "completeUploadWithFinalizationLock",
                1L, "cid-fin-err", "suid-1", fin, (Executor) Runnable::run, eventPublisher, this))
                .isInstanceOf(GeneralException.class);
        assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(
                service, "completeUploadWithFinalizationLock",
                1L, "cid-fin-err", "suid-1", fin, (Executor) Runnable::run, eventPublisher, this))
                .isInstanceOf(GeneralException.class);
        assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(
                service, "completeUploadWithFinalizationLock",
                1L, "cid-fin-err", "suid-1", fin, (Executor) Runnable::run, eventPublisher, this))
                .isInstanceOf(GeneralException.class);
        assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(
                service, "completeUploadWithFinalizationLock",
                1L, "cid-fin-err", "suid-1", fin, (Executor) Runnable::run, eventPublisher, this))
                .isInstanceOf(RuntimeException.class);
    }
}
