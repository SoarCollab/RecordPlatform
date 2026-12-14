package cn.flying.service.sunset;

import cn.flying.common.constant.ResultEnum;
import cn.flying.common.exception.GeneralException;
import cn.flying.common.tenant.TenantContext;
import cn.flying.dao.dto.File;
import cn.flying.dao.mapper.AttestationBatchMapper;
import cn.flying.dao.mapper.AttestationLeafMapper;
import cn.flying.dao.mapper.FileMapper;
import cn.flying.dao.mapper.FileShareMapper;
import cn.flying.dao.mapper.FriendFileShareMapper;
import cn.flying.service.attestation.AttestationBatchPersistenceService;
import cn.flying.service.encryption.EncryptionStrategyFactory;
import cn.flying.service.encryption.FramedAeadWriter;
import cn.flying.service.key.CryptoSuitePolicyService;
import cn.flying.service.key.FileKeyDeliveryProperties;
import cn.flying.service.key.FileKeyEnvelopeService;
import cn.flying.service.key.FileKeyGrantEnvelopeBinding;
import cn.flying.service.key.FileKeyGrantService;
import cn.flying.service.manifest.ChunkManifestService;
import cn.flying.service.manifest.backfill.ManifestGovernanceStatusService;
import cn.flying.service.proof.ProofBundleService;
import cn.flying.service.proof.ProofBundleServiceImpl;
import cn.flying.service.remote.FileRemoteClient;
import cn.flying.service.assistant.FileUploadRedisStateManager;
import cn.flying.service.upload.LegacyChunkUploadService;
import cn.flying.service.upload.UploadCleanupRecoveryService;
import cn.flying.service.upload.UploadSessionSupport;
import cn.flying.service.verifier.ProofBundleVerifier;
import cn.flying.service.verifier.ProofBundleVerifierImpl;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.Executor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Verifies sunset deprecation markers, runtime kill switches, dynamic Nacos/Environment reload,
 * and unified invocation counters for legacy upload, proof-bundle v1.1, and plaintext-v0 paths.
 */
@DisplayName("LegacyPathSunsetSwitch Tests")
class LegacyPathSunsetSwitchTest {

    @Test
    @DisplayName("Legacy upload kill switch should block startUpload while letting in-flight sessions drain")
    @SuppressWarnings("deprecation")
    void legacyUploadMutationsShouldBlockNewSessionsAndDrainInFlightWhenDisabled() {
        LegacyChunkUploadService service = new LegacyChunkUploadService(
                mock(FileUploadRedisStateManager.class),
                mock(EncryptionStrategyFactory.class),
                mock(FramedAeadWriter.class),
                mock(UploadSessionSupport.class),
                mock(UploadCleanupRecoveryService.class)
        );
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        service.setMeterRegistry(meterRegistry);
        service.setLegacyProxyEnabled(false);

        assertThat(service.isLegacyProxyEnabled()).isFalse();
        assertThatThrownBy(() -> service.startUpload(
                1L, "a.txt", 10L, "text/plain", null, 10, 1, null, null))
                .isInstanceOf(GeneralException.class)
                .satisfies(ex -> {
                    GeneralException ge = (GeneralException) ex;
                    assertThat(ge.getResultEnum()).isEqualTo(ResultEnum.FILE_UPLOAD_ERROR);
                    assertThat(String.valueOf(ge.getData())).contains("后端代理分片上传已停用");
                });

        // In-flight operations continue past the kill switch and report UPLOAD_SESSION_NOT_FOUND rather than blocking.
        assertThatThrownBy(() -> service.uploadChunk(1L, "cid", 0, null, (Executor) Runnable::run))
                .isInstanceOf(GeneralException.class)
                .satisfies(ex -> assertThat(((GeneralException) ex).getResultEnum())
                        .isEqualTo(ResultEnum.UPLOAD_SESSION_NOT_FOUND));
        assertThatThrownBy(() -> service.completeUpload(1L, "cid", (Executor) Runnable::run, null, this))
                .isInstanceOf(GeneralException.class)
                .satisfies(ex -> assertThat(((GeneralException) ex).getResultEnum())
                        .isEqualTo(ResultEnum.UPLOAD_SESSION_NOT_FOUND));
        assertThatThrownBy(() -> service.pauseUpload(1L, "cid"))
                .isInstanceOf(GeneralException.class)
                .satisfies(ex -> assertThat(((GeneralException) ex).getResultEnum())
                        .isEqualTo(ResultEnum.UPLOAD_SESSION_NOT_FOUND));
        assertThatThrownBy(() -> service.resumeUpload(1L, "cid"))
                .isInstanceOf(GeneralException.class)
                .satisfies(ex -> assertThat(((GeneralException) ex).getResultEnum())
                        .isEqualTo(ResultEnum.UPLOAD_SESSION_NOT_FOUND));
        assertThatThrownBy(() -> service.getUploadProgress(1L, "missing"))
                .isInstanceOf(GeneralException.class)
                .satisfies(ex -> assertThat(((GeneralException) ex).getResultEnum())
                        .isEqualTo(ResultEnum.UPLOAD_SESSION_NOT_FOUND));

        assertThat(meterRegistry.counter(
                LegacyPathTelemetry.METRIC_NAME,
                "path", LegacyPathTelemetry.PATH_LEGACY_CHUNK_PROXY_UPLOAD,
                "operation", "startUpload",
                "outcome", LegacyPathTelemetry.OUTCOME_DISABLED
        ).count()).isEqualTo(1.0);
        assertThat(meterRegistry.counter(
                LegacyPathTelemetry.METRIC_NAME,
                "path", LegacyPathTelemetry.PATH_LEGACY_CHUNK_PROXY_UPLOAD,
                "operation", "uploadChunk",
                "outcome", LegacyPathTelemetry.OUTCOME_ALLOWED
        ).count()).isEqualTo(1.0);
        assertThat(meterRegistry.counter(
                LegacyPathTelemetry.METRIC_NAME,
                "path", LegacyPathTelemetry.PATH_LEGACY_CHUNK_PROXY_UPLOAD,
                "operation", "completeUpload",
                "outcome", LegacyPathTelemetry.OUTCOME_ALLOWED
        ).count()).isEqualTo(1.0);
        assertThat(meterRegistry.counter(
                LegacyPathTelemetry.METRIC_NAME,
                "path", LegacyPathTelemetry.PATH_LEGACY_CHUNK_PROXY_UPLOAD,
                "operation", "getUploadProgress",
                "outcome", LegacyPathTelemetry.OUTCOME_ALLOWED
        ).count()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("Legacy proxy and proof switches dynamically resolve Nacos/Environment updates")
    @SuppressWarnings("deprecation")
    void runtimeSwitchesReadLiveEnvironmentProperties() {
        MockEnvironment env = new MockEnvironment()
                .withProperty("upload.legacy-proxy.enabled", "true")
                .withProperty("proof.legacy-bundle-v1-1.enabled", "true");
        StaticListableBeanFactory beanFactory = new StaticListableBeanFactory();
        beanFactory.addBean("environment", env);

        LegacyChunkUploadService uploadService = new LegacyChunkUploadService(
                mock(FileUploadRedisStateManager.class),
                mock(EncryptionStrategyFactory.class),
                mock(FramedAeadWriter.class),
                mock(UploadSessionSupport.class),
                mock(UploadCleanupRecoveryService.class)
        );
        ReflectionTestUtils.setField(uploadService, "environmentProvider",
                beanFactory.getBeanProvider(org.springframework.core.env.Environment.class));

        ProofBundleServiceImpl proofService = new ProofBundleServiceImpl(
                mock(FileMapper.class),
                mock(AttestationLeafMapper.class),
                mock(AttestationBatchMapper.class),
                mock(FileRemoteClient.class),
                mock(ChunkManifestService.class),
                mock(ManifestGovernanceStatusService.class),
                mock(CryptoSuitePolicyService.class),
                mock(AttestationBatchPersistenceService.class)
        );
        ReflectionTestUtils.setField(proofService, "environmentProvider",
                beanFactory.getBeanProvider(org.springframework.core.env.Environment.class));

        assertThat(uploadService.isLegacyProxyEnabled()).isTrue();
        assertThat(proofService.isLegacyBundleV11Enabled()).isTrue();

        env.setProperty("upload.legacy-proxy.enabled", "false");
        env.setProperty("proof.legacy-bundle-v1-1.enabled", "false");

        assertThat(uploadService.isLegacyProxyEnabled()).isFalse();
        assertThat(proofService.isLegacyBundleV11Enabled()).isFalse();

        // Explicit test override takes precedence and clearing it restores live Environment resolution.
        uploadService.setLegacyProxyEnabled(true);
        proofService.setLegacyBundleV11Enabled(true);
        assertThat(uploadService.isLegacyProxyEnabled()).isTrue();
        assertThat(proofService.isLegacyBundleV11Enabled()).isTrue();

        uploadService.clearLegacyProxyOverride();
        proofService.clearLegacyBundleV11Override();
        assertThat(uploadService.isLegacyProxyEnabled()).isFalse();
        assertThat(proofService.isLegacyBundleV11Enabled()).isFalse();

        // Blank or non-boolean property values should safely fall back to configured @Value defaults.
        env.setProperty("upload.legacy-proxy.enabled", "");
        env.setProperty("proof.legacy-bundle-v1-1.enabled", "");
        assertThat(uploadService.isLegacyProxyEnabled()).isTrue();
        assertThat(proofService.isLegacyBundleV11Enabled()).isTrue();

        env.setProperty("upload.legacy-proxy.enabled", "not-a-bool");
        env.setProperty("proof.legacy-bundle-v1-1.enabled", "invalid-flag");
        assertThat(uploadService.isLegacyProxyEnabled()).isTrue();
        assertThat(proofService.isLegacyBundleV11Enabled()).isTrue();
    }

    @Test
    @DisplayName("Legacy proof bundle v1.1 records disabled when off and allowed when enabled")
    @SuppressWarnings("deprecation")
    void proofBundleV11ShouldRecordDisabledAndAllowedOutcomes() {
        ProofBundleServiceImpl service = new ProofBundleServiceImpl(
                mock(FileMapper.class),
                mock(AttestationLeafMapper.class),
                mock(AttestationBatchMapper.class),
                mock(FileRemoteClient.class),
                mock(ChunkManifestService.class),
                mock(ManifestGovernanceStatusService.class),
                mock(CryptoSuitePolicyService.class),
                mock(AttestationBatchPersistenceService.class)
        );
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        service.setMeterRegistry(meterRegistry);

        service.setLegacyBundleV11Enabled(false);
        assertThatThrownBy(() -> service.exportByFileId(1L, 100L))
                .isInstanceOf(GeneralException.class)
                .satisfies(ex -> {
                    GeneralException ge = (GeneralException) ex;
                    assertThat(ge.getResultEnum()).isEqualTo(ResultEnum.FILE_ACCEPT_NOT_SUPPORT);
                    assertThat(String.valueOf(ge.getData())).contains("未签名证明包 v1.1 已停用");
                });
        assertThatThrownBy(() -> service.exportByLeafId(1L, 200L))
                .isInstanceOf(GeneralException.class)
                .satisfies(ex -> {
                    GeneralException ge = (GeneralException) ex;
                    assertThat(ge.getResultEnum()).isEqualTo(ResultEnum.FILE_ACCEPT_NOT_SUPPORT);
                    assertThat(String.valueOf(ge.getData())).contains("未签名证明包 v1.1 已停用");
                });

        service.setLegacyBundleV11Enabled(true);
        assertThatThrownBy(() -> TenantContext.callWithTenant(1L, () -> service.exportByFileId(1L, 100L)))
                .isInstanceOf(GeneralException.class)
                .satisfies(ex -> assertThat(((GeneralException) ex).getResultEnum())
                        .isEqualTo(ResultEnum.FILE_NOT_EXIST));

        assertThat(meterRegistry.counter(
                LegacyPathTelemetry.METRIC_NAME,
                "path", LegacyPathTelemetry.PATH_LEGACY_PROOF_BUNDLE_V1_1,
                "operation", "exportByFileId",
                "outcome", LegacyPathTelemetry.OUTCOME_DISABLED
        ).count()).isEqualTo(1.0);
        assertThat(meterRegistry.counter(
                LegacyPathTelemetry.METRIC_NAME,
                "path", LegacyPathTelemetry.PATH_LEGACY_PROOF_BUNDLE_V1_1,
                "operation", "exportByLeafId",
                "outcome", LegacyPathTelemetry.OUTCOME_DISABLED
        ).count()).isEqualTo(1.0);
        assertThat(meterRegistry.counter(
                LegacyPathTelemetry.METRIC_NAME,
                "path", LegacyPathTelemetry.PATH_LEGACY_PROOF_BUNDLE_V1_1,
                "operation", "exportByFileId",
                "outcome", LegacyPathTelemetry.OUTCOME_ALLOWED
        ).count()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("Plaintext-v0 delivery records disabled past deadline and allowed inside migration window")
    @SuppressWarnings("deprecation")
    void plaintextV0ShouldRecordDisabledAndAllowedOutcomes() {
        FileKeyDeliveryProperties properties = new FileKeyDeliveryProperties();
        properties.setGrantTtl(Duration.ofSeconds(60));
        properties.setRetryWindow(Duration.ofSeconds(10));
        properties.setMaxSameSessionRetries(1);
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        FileKeyEnvelopeService envelopeService = mock(FileKeyEnvelopeService.class);

        FileKeyGrantService grantService = new FileKeyGrantService(
                mock(StringRedisTemplate.class),
                mock(FileMapper.class),
                mock(FileShareMapper.class),
                mock(FriendFileShareMapper.class),
                envelopeService,
                properties,
                meterRegistry
        );

        File file = new File().setId(1L).setTenantId(1L).setUid(10L).setFileHash("h1");
        FileKeyGrantEnvelopeBinding binding = new FileKeyGrantEnvelopeBinding(
                1L, 1L, 1L, 1, "h1",
                FileKeyEnvelopeService.RECIPIENT_TYPE_OWNER, 10L, 1,
                "RP-AES256-GCM-FRAMED-V2", "UNSIGNED-V1", "NONE-V1",
                "RP-MERKLE-SHA256-V1", "FRAMED_AEAD_V2", "local", 1, "k1", false);

        assertThatThrownBy(() -> grantService.deliverLegacyPlaintext(file, binding, 10L))
                .isInstanceOf(GeneralException.class);

        assertThat(meterRegistry.counter(
                LegacyPathTelemetry.METRIC_NAME,
                "path", LegacyPathTelemetry.PATH_LEGACY_KEY_GRANT_PLAINTEXT_V0,
                "operation", "deliverLegacyPlaintext",
                "outcome", LegacyPathTelemetry.OUTCOME_DISABLED
        ).count()).isEqualTo(1.0);

        properties.setLegacyPlaintextEnabled(true);
        properties.setLegacyPlaintextNotAfter(java.time.Instant.now().plusSeconds(60));
        when(envelopeService.unwrapGrantBinding(any(), any(), any(), any()))
                .thenReturn(Optional.of("legacy-plaintext-key"));
        assertThat(grantService.deliverLegacyPlaintext(file, binding, 10L))
                .isEqualTo("legacy-plaintext-key");
        assertThat(meterRegistry.counter(
                LegacyPathTelemetry.METRIC_NAME,
                "path", LegacyPathTelemetry.PATH_LEGACY_KEY_GRANT_PLAINTEXT_V0,
                "operation", "deliverLegacyPlaintext",
                "outcome", LegacyPathTelemetry.OUTCOME_ALLOWED
        ).count()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("Deprecated sunset annotations should be present on legacy entrypoints")
    void sunsetAnnotationsShouldBePresent() throws NoSuchMethodException, NoSuchFieldException {
        assertThat(LegacyChunkUploadService.class.getAnnotation(Deprecated.class)).isNotNull();
        assertThat(ProofBundleService.class.getAnnotation(Deprecated.class)).isNotNull();
        assertThat(ProofBundleServiceImpl.class.getAnnotation(Deprecated.class)).isNotNull();
        assertThat(ProofBundleVerifier.class.getAnnotation(Deprecated.class)).isNotNull();
        assertThat(ProofBundleVerifierImpl.class.getAnnotation(Deprecated.class)).isNotNull();
        assertThat(FileKeyGrantService.class.getField("PROTOCOL_PLAINTEXT_V0")
                .getAnnotation(Deprecated.class)).isNotNull();
        assertThat(FileKeyGrantService.class.getMethod(
                        "deliverLegacyPlaintext", File.class, FileKeyGrantEnvelopeBinding.class, Long.class)
                .getAnnotation(Deprecated.class)).isNotNull();
    }
}
