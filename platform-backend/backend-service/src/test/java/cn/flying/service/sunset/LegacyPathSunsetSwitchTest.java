package cn.flying.service.sunset;

import cn.flying.common.constant.ResultEnum;
import cn.flying.common.exception.GeneralException;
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
import cn.flying.service.upload.DirectUploadFinalizationService;
import cn.flying.service.upload.LegacyChunkUploadService;
import cn.flying.service.upload.UploadCleanupRecoveryService;
import cn.flying.service.upload.UploadSessionSupport;
import cn.flying.service.verifier.ProofBundleVerifier;
import cn.flying.service.verifier.ProofBundleVerifierImpl;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.util.concurrent.Executor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/**
 * Verifies sunset deprecation markers, runtime kill switches, and invocation counters
 * for legacy upload, proof-bundle v1.1, and plaintext-v0 key delivery paths.
 */
@DisplayName("LegacyPathSunsetSwitch Tests")
class LegacyPathSunsetSwitchTest {

    @Test
    @DisplayName("Legacy upload mutations should block and increment metric when disabled")
    @SuppressWarnings("deprecation")
    void legacyUploadMutationsShouldBlockWhenDisabled() {
        LegacyChunkUploadService service = new LegacyChunkUploadService(
                mock(FileUploadRedisStateManager.class),
                mock(EncryptionStrategyFactory.class),
                mock(FramedAeadWriter.class),
                mock(UploadSessionSupport.class),
                mock(DirectUploadFinalizationService.class),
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
        assertThatThrownBy(() -> service.uploadChunk(1L, "cid", 0, null, (Executor) Runnable::run))
                .isInstanceOf(GeneralException.class);
        assertThatThrownBy(() -> service.completeUpload(1L, "cid", (Executor) Runnable::run, null, this))
                .isInstanceOf(GeneralException.class);
        assertThatThrownBy(() -> service.pauseUpload(1L, "cid"))
                .isInstanceOf(GeneralException.class);
        assertThatThrownBy(() -> service.resumeUpload(1L, "cid"))
                .isInstanceOf(GeneralException.class);

        double blockedCount = meterRegistry.counter(
                LegacyChunkUploadService.METRIC_LEGACY_PATH_INVOCATIONS,
                "path", "proxy_chunk_upload",
                "operation", "startUpload",
                "outcome", "blocked"
        ).count();
        assertThat(blockedCount).isEqualTo(1.0);
    }

    @Test
    @DisplayName("Legacy upload read-only query paths remain allowed for in-flight sessions when disabled")
    @SuppressWarnings("deprecation")
    void legacyUploadProgressShouldReportNotFoundRatherThanSwitchBlockWhenDisabled() {
        LegacyChunkUploadService service = new LegacyChunkUploadService(
                mock(FileUploadRedisStateManager.class),
                mock(EncryptionStrategyFactory.class),
                mock(FramedAeadWriter.class),
                mock(UploadSessionSupport.class),
                mock(DirectUploadFinalizationService.class),
                mock(UploadCleanupRecoveryService.class)
        );
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        service.setMeterRegistry(meterRegistry);
        service.setLegacyProxyEnabled(false);

        assertThatThrownBy(() -> service.getUploadProgress(1L, "missing"))
                .isInstanceOf(GeneralException.class)
                .satisfies(ex -> assertThat(((GeneralException) ex).getResultEnum())
                        .isEqualTo(ResultEnum.UPLOAD_SESSION_NOT_FOUND));

        double allowedCount = meterRegistry.counter(
                LegacyChunkUploadService.METRIC_LEGACY_PATH_INVOCATIONS,
                "path", "proxy_chunk_upload",
                "operation", "getUploadProgress",
                "outcome", "allowed"
        ).count();
        assertThat(allowedCount).isEqualTo(1.0);
    }

    @Test
    @DisplayName("Legacy proof bundle v1.1 export should block and count metric when disabled")
    @SuppressWarnings("deprecation")
    void proofBundleV11ShouldBlockWhenDisabled() {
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
                    assertThat(ge.getResultEnum()).isEqualTo(ResultEnum.PARAM_IS_INVALID);
                    assertThat(String.valueOf(ge.getData())).contains("未签名证明包 v1.1 已停用");
                });
        assertThatThrownBy(() -> service.exportByLeafId(1L, 200L))
                .isInstanceOf(GeneralException.class)
                .satisfies(ex -> {
                    GeneralException ge = (GeneralException) ex;
                    assertThat(ge.getResultEnum()).isEqualTo(ResultEnum.PARAM_IS_INVALID);
                    assertThat(String.valueOf(ge.getData())).contains("未签名证明包 v1.1 已停用");
                });

        assertThat(meterRegistry.counter(
                ProofBundleServiceImpl.METRIC_LEGACY_PATH_INVOCATIONS,
                "path", "proof_bundle_v1_1",
                "operation", "exportByFileId",
                "outcome", "blocked"
        ).count()).isEqualTo(1.0);
        assertThat(meterRegistry.counter(
                ProofBundleServiceImpl.METRIC_LEGACY_PATH_INVOCATIONS,
                "path", "proof_bundle_v1_1",
                "operation", "exportByLeafId",
                "outcome", "blocked"
        ).count()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("Hard-expired plaintext-v0 delivery should record blocked counter")
    @SuppressWarnings("deprecation")
    void plaintextV0ShouldRecordBlockedInvocationPastDeadline() {
        FileKeyDeliveryProperties properties = new FileKeyDeliveryProperties();
        properties.setGrantTtl(Duration.ofSeconds(60));
        properties.setRetryWindow(Duration.ofSeconds(10));
        properties.setMaxSameSessionRetries(1);
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();

        FileKeyGrantService grantService = new FileKeyGrantService(
                mock(StringRedisTemplate.class),
                mock(FileMapper.class),
                mock(FileShareMapper.class),
                mock(FriendFileShareMapper.class),
                mock(FileKeyEnvelopeService.class),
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
                "record_platform_legacy_path_invocations_total",
                "path", "plaintext_v0_key_delivery",
                "operation", "deliverLegacyPlaintext",
                "outcome", "blocked"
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
