package cn.flying.service.impl;

import cn.flying.common.util.UidEncoder;
import cn.flying.dao.vo.file.FileUploadState;
import cn.flying.service.FileService;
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
import cn.flying.service.upload.LegacyChunkUploadService;
import cn.flying.service.upload.UploadCleanupRecoveryService;
import cn.flying.service.upload.UploadSessionSupport;
import cn.flying.test.builders.FileUploadStateTestBuilder;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.context.ApplicationEventPublisher;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.Executor;
import java.util.function.Function;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Comprehensive tests for file cleanup with persisted paths.
 * Verifies cleanup workflow using stored paths, retry mechanism, and backward compatibility.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("FileUploadService Cleanup Tests with Persisted Paths")
class FileUploadServiceCleanupTest {

    @Mock
    private FileUploadRedisStateManager redisStateManager;

    @Mock
    private EncryptionStrategyFactory encryptionStrategyFactory;

    @Mock
    private FileService fileService;

    @Mock
    private ApplicationEventPublisher eventPublisher;

    @Mock
    private QuotaService quotaService;

    @Mock
    private RedissonClient redissonClient;

    @Mock
    private RLock finalizationLock;

    private UploadCleanupRecoveryService uploadCleanupRecoveryService;
    private FileUploadServiceImpl fileUploadService;

    @TempDir
    Path tempDir;

    private static MockedStatic<UidEncoder> uidEncoderMock;

    private static final Long USER_ID = 100L;
    private static final String SUID = "encoded_uid_100";
    private static final String CLIENT_ID = "test_client_cleanup_123";
    private static final int MAX_CLEANUP_RETRIES = 3;

    private Path uploadTempPath;
    private Path processedTempPath;

    @BeforeAll
    static void setUpClass() {
        uidEncoderMock = mockStatic(UidEncoder.class);
        uidEncoderMock.when(() -> UidEncoder.encodeUid(anyString())).thenReturn(SUID);
        uidEncoderMock.when(() -> UidEncoder.encodeCid(anyString())).thenReturn(CLIENT_ID);
    }

    @AfterAll
    static void tearDownClass() {
        if (uidEncoderMock != null) {
            uidEncoderMock.close();
        }
    }

    @BeforeEach
    void setUp() throws IOException {
        FileUploadStateTestBuilder.resetClientIdCounter();
        UploadSessionSupport support = new UploadSessionSupport(
                redisStateManager, fileService, quotaService, redissonClient,
                mock(FileRemoteClient.class), mock(FramedManifestFinalizationService.class));
        DirectUploadFinalizationService finalizationService = new DirectUploadFinalizationService(
                redisStateManager, fileService, quotaService, mock(FileRemoteClient.class),
                mock(ChunkManifestService.class), support);
        uploadCleanupRecoveryService = new UploadCleanupRecoveryService(
                redisStateManager, fileService, support, finalizationService);
        DirectUploadSessionService directSessionService = new DirectUploadSessionService(
                redisStateManager, mock(FileRemoteClient.class), support, uploadCleanupRecoveryService);
        LegacyChunkUploadService legacyService = new LegacyChunkUploadService(
                redisStateManager, encryptionStrategyFactory, mock(FramedAeadWriter.class),
                support, uploadCleanupRecoveryService);
        EncryptionProperties encryptionProperties = mock(EncryptionProperties.class);
        fileUploadService = new FileUploadServiceImpl(
                (Executor) Runnable::run,
                eventPublisher,
                encryptionProperties,
                directSessionService,
                finalizationService,
                uploadCleanupRecoveryService,
                legacyService);
        lenient().when(redissonClient.getLock(anyString())).thenReturn(finalizationLock);
        lenient().when(finalizationLock.tryLock()).thenReturn(true);
        lenient().when(redisStateManager.executeWithSessionStateLock(anyString(), any()))
                .thenAnswer(invocation -> {
                    String clientId = invocation.getArgument(0);
                    @SuppressWarnings("unchecked")
                    Function<FileUploadState, Object> action = invocation.getArgument(1);
                    return action.apply(redisStateManager.getState(clientId));
                });

        // Create temp directories for testing
        support.setBaseDirectories(tempDir.resolve("uploads"), tempDir.resolve("processed"));
        uploadTempPath = tempDir.resolve("uploads").resolve(SUID).resolve(CLIENT_ID);
        processedTempPath = tempDir.resolve("processed").resolve(SUID).resolve(CLIENT_ID);
        Files.createDirectories(uploadTempPath);
        Files.createDirectories(processedTempPath);

        // Create some test files
        Files.createFile(uploadTempPath.resolve("chunk_0"));
        Files.createFile(uploadTempPath.resolve("chunk_1"));
        Files.createFile(processedTempPath.resolve("encrypted_chunk_0"));
        Files.createFile(processedTempPath.resolve("encrypted_chunk_1"));
    }

    /**
     * Test 1: Normal cleanup using persisted paths
     * Verifies that cleanup successfully uses uploadTempPath and processedTempPath from state
     */
    @Test
    @DisplayName("testCleanupWithPersistedPaths_Success - Normal cleanup uses persisted paths")
    void testCleanupWithPersistedPaths_Success() throws Exception {
        // Arrange
        FileUploadState state = FileUploadStateTestBuilder.anUploadState();
        state.setClientId(CLIENT_ID);
        state.setSuid(SUID);
        state.setUploadTempPath(uploadTempPath.toString());
        state.setProcessedTempPath(processedTempPath.toString());
        state.setCleanupRetryCount(null);

        when(redisStateManager.getState(CLIENT_ID)).thenReturn(state);
        doNothing().when(redisStateManager).removeSession(CLIENT_ID, SUID);

        // Verify directories exist before cleanup
        assertTrue(Files.exists(uploadTempPath));
        assertTrue(Files.exists(processedTempPath));
        assertTrue(Files.exists(uploadTempPath.resolve("chunk_0")));
        assertTrue(Files.exists(processedTempPath.resolve("encrypted_chunk_0")));

        // Act
        boolean result = invokeCleanupUploadSessionInternal(SUID, CLIENT_ID);

        // Assert
        assertTrue(result, "Cleanup should succeed");
        verify(redisStateManager, times(2)).getState(CLIENT_ID);
        verify(redisStateManager, times(1)).removeSession(CLIENT_ID, SUID);
        verify(redisStateManager, never()).updateState(any());

        // Verify directories are cleaned up
        assertFalse(Files.exists(uploadTempPath));
        assertFalse(Files.exists(processedTempPath));
    }

    /**
     * Test 2: Cleanup without SUID uses persisted paths
     * Verifies that scheduled cleanup (without SUID) can still clean up using persisted paths
     */
    @Test
    @DisplayName("testCleanupWithoutSUID_UsesPersistedPaths - Scheduled cleanup uses persisted paths")
    void testCleanupWithoutSUID_UsesPersistedPaths() throws Exception {
        // Arrange
        FileUploadState state = FileUploadStateTestBuilder.anUploadState();
        state.setClientId(CLIENT_ID);
        state.setSuid(SUID);
        state.setUploadTempPath(uploadTempPath.toString());
        state.setProcessedTempPath(processedTempPath.toString());
        state.setCleanupRetryCount(0);

        when(redisStateManager.getState(CLIENT_ID)).thenReturn(state);
        doNothing().when(redisStateManager).removeSession(CLIENT_ID, SUID);

        // Verify directories exist before cleanup
        assertTrue(Files.exists(uploadTempPath));
        assertTrue(Files.exists(processedTempPath));

        // Act - Pass empty SUID to simulate scheduled cleanup
        boolean result = invokeCleanupUploadSessionInternal("", CLIENT_ID);

        // Assert
        assertTrue(result, "Cleanup should succeed even without SUID");
        verify(redisStateManager, times(2)).getState(CLIENT_ID);
        verify(redisStateManager, times(1)).removeSession(CLIENT_ID, SUID);

        // Verify directories are cleaned up
        assertFalse(Files.exists(uploadTempPath));
        assertFalse(Files.exists(processedTempPath));
    }

    /**
     * Test 3: Cleanup retry mechanism
     * Verifies that cleanup succeeds even with non-existent paths (already cleaned)
     */
    @Test
    @DisplayName("testCleanupRetry_WithRetryCount - Cleanup succeeds with non-existent paths")
    void testCleanupRetry_WithRetryCount() throws Exception {
        // Arrange - Non-existent paths should not cause failure
        FileUploadState state = FileUploadStateTestBuilder.anUploadState();
        state.setClientId(CLIENT_ID);
        state.setSuid(SUID);
        state.setCleanupRetryCount(0);

        // Non-existent paths inside allowed base dirs (already cleaned or never created)
        Path nonExistentUploadPath = tempDir.resolve("uploads").resolve("non_existent");
        Path nonExistentProcessedPath = tempDir.resolve("processed").resolve("non_existent");
        state.setUploadTempPath(nonExistentUploadPath.toString());
        state.setProcessedTempPath(nonExistentProcessedPath.toString());

        when(redisStateManager.getState(CLIENT_ID)).thenReturn(state);
        doNothing().when(redisStateManager).removeSession(CLIENT_ID, SUID);

        // Act
        boolean result = invokeCleanupUploadSessionInternal(SUID, CLIENT_ID);

        // Assert - Should succeed because non-existent directories are considered already cleaned
        assertTrue(result, "Cleanup should succeed when paths don't exist (already cleaned)");
        verify(redisStateManager, times(1)).removeSession(CLIENT_ID, SUID);
        verify(redisStateManager, never()).updateState(any());
    }

    /**
     * Test 4: Cleanup exceeds max retries
     * Verifies that cleanup retains bounded manual-reconciliation evidence after max retries
     */
    @Test
    @DisplayName("testCleanupRetry_ExceedsMaxRetries - Force cleanup after max retries")
    void testCleanupRetry_ExceedsMaxRetries() throws Exception {
        // Arrange
        FileUploadState state = FileUploadStateTestBuilder.anUploadState();
        state.setClientId(CLIENT_ID);
        state.setSuid(SUID);
        state.setUploadTempPath(uploadTempPath.toString());
        state.setProcessedTempPath(processedTempPath.toString());
        state.setCleanupRetryCount(MAX_CLEANUP_RETRIES); // Already at max

        when(redisStateManager.getState(CLIENT_ID)).thenReturn(state);
        doNothing().when(redisStateManager).removeSession(CLIENT_ID, SUID);

        // Act
        boolean result = invokeCleanupUploadSessionInternal(SUID, CLIENT_ID);

        // Assert
        assertFalse(result, "Cleanup should retain evidence after reaching max retries");
        verify(redisStateManager, never()).removeSession(CLIENT_ID, SUID);
        verify(redisStateManager, never()).updateState(any());
        verify(redisStateManager).retainManualReconciliationState(
                eq(state), eq("cleanup_manual_required"), eq(7L * 24 * 60 * 60));
    }

    /**
     * Test 5: Backward compatibility - cleanup without persisted paths
     * Verifies that cleanup falls back to SUID-based path construction for old sessions
     */
    @Test
    @DisplayName("testCleanup_BackwardCompatibility - Falls back to SUID for old sessions")
    void testCleanup_BackwardCompatibility() throws Exception {
        // Arrange - Old session without persisted paths
        FileUploadState state = FileUploadStateTestBuilder.anUploadState();
        state.setClientId(CLIENT_ID);
        state.setSuid(SUID);
        state.setUploadTempPath(null); // No persisted path
        state.setProcessedTempPath(null); // No persisted path
        state.setCleanupRetryCount(0);

        when(redisStateManager.getState(CLIENT_ID)).thenReturn(state);
        doNothing().when(redisStateManager).removeSession(CLIENT_ID, SUID);

        // We need to mock the path construction methods since they use real filesystem
        // The service will try to construct paths using SUID

        // Act
        boolean result = invokeCleanupUploadSessionInternal(SUID, CLIENT_ID);

        // Assert
        assertTrue(result, "Cleanup should succeed with SUID fallback");
        verify(redisStateManager, times(2)).getState(CLIENT_ID);
        verify(redisStateManager, times(1)).removeSession(CLIENT_ID, SUID);
    }

    /**
     * Test 6: Cleanup with null SUID and null persisted paths
     * Verifies that unverifiable paths retain Redis evidence for retry
     */
    @Test
    @DisplayName("testCleanup_NullSuidAndNullPaths - Skips filesystem, clears Redis")
    void testCleanup_NullSuidAndNullPaths() throws Exception {
        // Arrange
        FileUploadState state = FileUploadStateTestBuilder.anUploadState();
        state.setClientId(CLIENT_ID);
        state.setSuid(null);
        state.setUploadTempPath(null);
        state.setProcessedTempPath(null);
        state.setCleanupRetryCount(0);

        when(redisStateManager.getState(CLIENT_ID)).thenReturn(state);
        doNothing().when(redisStateManager).removeSession(CLIENT_ID, "");

        // Act
        boolean result = invokeCleanupUploadSessionInternal("", CLIENT_ID);

        // Assert
        assertFalse(result, "Cleanup must retain state when no verified path identity exists");
        verify(redisStateManager, never()).removeSession(CLIENT_ID, "");
        verify(redisStateManager).updateState(state);
    }

    /**
     * Test 7: Cleanup increments retry count correctly
     * Verifies that cleanup succeeds with invalid paths (graceful handling)
     */
    @Test
    @DisplayName("testCleanup_RetryCountProgression - Invalid paths are handled gracefully")
    void testCleanup_RetryCountProgression() throws Exception {
        // Arrange - Retry count = 1, invalid paths
        FileUploadState state = FileUploadStateTestBuilder.anUploadState();
        state.setClientId(CLIENT_ID);
        state.setSuid(SUID);
        state.setUploadTempPath("/invalid/path/upload");
        state.setProcessedTempPath("/invalid/path/processed");
        state.setCleanupRetryCount(1);

        when(redisStateManager.getState(CLIENT_ID)).thenReturn(state);
        doNothing().when(redisStateManager).removeSession(CLIENT_ID, SUID);

        // Act
        boolean result = invokeCleanupUploadSessionInternal(SUID, CLIENT_ID);

        // Assert - Out-of-bounds paths must be rejected and increment cleanup retry count
        assertFalse(result, "Cleanup must reject out-of-bounds temp paths");
        assertEquals(2, state.getCleanupRetryCount());
        verify(redisStateManager, never()).removeSession(CLIENT_ID, SUID);
        verify(redisStateManager, times(1)).updateState(state);
    }

    /**
     * Test 8: Cleanup with state not found
     * Verifies cleanup handles missing state gracefully
     */
    @Test
    @DisplayName("testCleanup_StateNotFound - Handles missing state gracefully")
    void testCleanup_StateNotFound() throws Exception {
        // Arrange
        when(redisStateManager.getState(CLIENT_ID)).thenReturn(null);

        // Act
        boolean result = invokeCleanupUploadSessionInternal(SUID, CLIENT_ID);

        // Assert
        assertFalse(result, "Cleanup should return false when state not found");
        verify(redisStateManager, never()).removeSession(eq(CLIENT_ID), anyString());
        verify(redisStateManager).clearSessionIndexes(CLIENT_ID);
        verify(redisStateManager, never()).removePausedSession(CLIENT_ID);
    }

    /**
     * Test 9: Cleanup with persisted paths handles partial directory cleanup
     * Verifies cleanup works even if one directory is missing
     */
    @Test
    @DisplayName("testCleanup_PartialDirectories - Handles missing directories gracefully")
    void testCleanup_PartialDirectories() throws Exception {
        // Arrange - Delete upload directory before cleanup
        deleteDirectory(uploadTempPath);

        FileUploadState state = FileUploadStateTestBuilder.anUploadState();
        state.setClientId(CLIENT_ID);
        state.setSuid(SUID);
        state.setUploadTempPath(uploadTempPath.toString());
        state.setProcessedTempPath(processedTempPath.toString());
        state.setCleanupRetryCount(0);

        when(redisStateManager.getState(CLIENT_ID)).thenReturn(state);
        doNothing().when(redisStateManager).removeSession(CLIENT_ID, SUID);

        // Verify only processed directory exists
        assertFalse(Files.exists(uploadTempPath));
        assertTrue(Files.exists(processedTempPath));

        // Act
        boolean result = invokeCleanupUploadSessionInternal(SUID, CLIENT_ID);

        // Assert
        assertTrue(result, "Cleanup should succeed even with missing upload directory");
        verify(redisStateManager, times(1)).removeSession(CLIENT_ID, SUID);
        assertFalse(Files.exists(processedTempPath));
    }

    /**
     * Test 10: Cleanup verifies correct method is called with persisted paths
     * Verifies that cleanupDirectory is called with the correct Path objects
     */
    @Test
    @DisplayName("testCleanup_VerifyMethodCalls - Correct paths passed to cleanup")
    void testCleanup_VerifyMethodCalls() throws Exception {
        // Arrange
        FileUploadState state = FileUploadStateTestBuilder.anUploadState();
        state.setClientId(CLIENT_ID);
        state.setSuid(SUID);
        state.setUploadTempPath(uploadTempPath.toString());
        state.setProcessedTempPath(processedTempPath.toString());
        state.setCleanupRetryCount(0);

        when(redisStateManager.getState(CLIENT_ID)).thenReturn(state);
        doNothing().when(redisStateManager).removeSession(CLIENT_ID, SUID);

        // Act
        boolean result = invokeCleanupUploadSessionInternal(SUID, CLIENT_ID);

        // Assert
        assertTrue(result);
        verify(redisStateManager, times(2)).getState(CLIENT_ID);
        verify(redisStateManager, times(1)).removeSession(CLIENT_ID, SUID);

        // Verify paths were used (directories should be deleted)
        assertFalse(Files.exists(uploadTempPath), "Upload directory should be deleted");
        assertFalse(Files.exists(processedTempPath), "Processed directory should be deleted");
    }

    // ==================== Helper Methods ====================

    /**
     * Invokes {@link UploadCleanupRecoveryService#cleanupUploadSessionInternal(String, String)} directly.
     */
    private boolean invokeCleanupUploadSessionInternal(String suid, String clientId) {
        return uploadCleanupRecoveryService.cleanupUploadSessionInternal(suid, clientId);
    }

    /**
     * Recursively deletes a directory and its contents
     */
    private void deleteDirectory(Path directory) throws IOException {
        if (Files.exists(directory)) {
            try (Stream<Path> walk = Files.walk(directory)) {
                walk.sorted((a, b) -> b.compareTo(a))
                    .forEach(path -> {
                        try {
                            Files.delete(path);
                        } catch (IOException e) {
                            // Ignore
                        }
                    });
            }
        }
    }
}
