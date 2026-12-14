package cn.flying.service.crypto;

import cn.flying.common.constant.ResultEnum;
import cn.flying.common.exception.GeneralException;
import cn.flying.service.key.CryptoAgilityProperties;
import cn.flying.service.key.CryptoSuiteFailureReason;
import cn.flying.service.key.CryptoSuiteIds;
import cn.flying.service.key.CryptoSuitePolicyService;
import cn.flying.service.key.CryptoSuiteRegistry;
import cn.flying.service.key.HybridKemWrappedKey;
import cn.flying.service.key.LocalMlKem768KeyEncapsulationService;
import cn.flying.service.proof.signed.LocalEd25519ProofSigningProvider;
import cn.flying.service.proof.signed.LocalMlDsa65ProofSigningProvider;
import cn.flying.service.proof.signed.MlDsaProofSigningProperties;
import cn.flying.service.proof.signed.ProofCanonicalizer;
import cn.flying.service.proof.signed.ProofSignature;
import cn.flying.service.proof.signed.ProofSigningKeyMetadata;
import cn.flying.service.proof.signed.ProofSigningProperties;
import cn.flying.service.proof.signed.ProofSigningProviderRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.Base64;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Verifies JDK 25 native ML-DSA-65 (JEP 497) and ML-KEM-768 (JEP 496) experimental dual-track
 * providers alongside strict backward compatibility of production Ed25519 Signed Proof ZIP v2.
 */
@DisplayName("JDK 25 Post-Quantum Providers (ML-DSA-65 & ML-KEM-768) Tests")
class PostQuantumProvidersTest {

    @Test
    @DisplayName("ML-DSA-65 provider signs, verifies, detects tampering, and stays gated in production mode")
    void mlDsa65ProviderDualTrackAndProductionGate() throws Exception {
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("ML-DSA-65");
        KeyPair mlDsaPair = kpg.generateKeyPair();

        MlDsaProofSigningProperties mlProps = new MlDsaProofSigningProperties();
        mlProps.setEnabled(true);
        mlProps.setKeyId("pqc-k1");
        mlProps.setKeyVersion(1);
        mlProps.setKeyStatus("ACTIVE");
        mlProps.setPrivateKeyPkcs8(Base64.getEncoder().encodeToString(mlDsaPair.getPrivate().getEncoded()));
        mlProps.setPublicKeySpki(Base64.getEncoder().encodeToString(mlDsaPair.getPublic().getEncoded()));

        ProofCanonicalizer canonicalizer = new ProofCanonicalizer();
        LocalMlDsa65ProofSigningProvider mlDsaProvider = new LocalMlDsa65ProofSigningProvider(mlProps, canonicalizer);
        assertThat(mlDsaProvider.diagnostics().available()).isTrue();

        ProofSigningKeyMetadata keyMeta = mlDsaProvider.currentKey();
        assertThat(keyMeta.algorithm()).isEqualTo("ML-DSA-65");
        assertThat(keyMeta.signatureSuite()).isEqualTo(CryptoSuiteIds.ML_DSA_65_DRAFT);
        assertThat(keyMeta.proofSuite()).isEqualTo(CryptoSuiteIds.SIGNED_PROOF_ZIP_V2_PQC_DRAFT);

        byte[] manifest = "{\"proofId\":\"p-1\",\"merkleRoot\":\"sha256:abc\"}".getBytes(StandardCharsets.UTF_8);
        ProofSignature signed = mlDsaProvider.sign(manifest, keyMeta);
        assertThat(mlDsaProvider.verify(manifest, signed.compactJws(), keyMeta)).isTrue();

        // Tampered manifest must fail verification
        byte[] tampered = "{\"proofId\":\"p-1\",\"merkleRoot\":\"sha256:def\"}".getBytes(StandardCharsets.UTF_8);
        assertThat(mlDsaProvider.verify(tampered, signed.compactJws(), keyMeta)).isFalse();

        // Production mode registry must reject experimental ML-DSA-65 signing
        CryptoAgilityProperties prodProps = new CryptoAgilityProperties();
        CryptoSuiteRegistry prodRegistry = new CryptoSuiteRegistry(prodProps, new SimpleMeterRegistry());
        CryptoSuitePolicyService policyService = mock(CryptoSuitePolicyService.class);
        ProofSigningProperties edProps = new ProofSigningProperties();
        LocalEd25519ProofSigningProvider edProvider = new LocalEd25519ProofSigningProvider(edProps, canonicalizer);
        ProofSigningProviderRegistry prodSigningRegistry = new ProofSigningProviderRegistry(
                List.of(edProvider, mlDsaProvider), policyService, prodRegistry, new SimpleMeterRegistry());

        assertThatThrownBy(() -> prodSigningRegistry.sign(manifest, keyMeta))
                .isInstanceOf(GeneralException.class)
                .satisfies(ex -> assertThat(((GeneralException) ex).getData().toString())
                        .contains(CryptoSuiteFailureReason.EXPERIMENTAL_NOT_ALLOWED.name()));
        assertThat(prodSigningRegistry.verify(manifest, signed.compactJws(), keyMeta)).isFalse();

        // Non-production experimental mode unlocks dual-track ML-DSA-65 signing & verification
        CryptoAgilityProperties expProps = new CryptoAgilityProperties();
        expProps.setProductionMode(false);
        expProps.setAllowExperimentalWrites(true);
        CryptoSuiteRegistry expRegistry = new CryptoSuiteRegistry(expProps, new SimpleMeterRegistry());
        ProofSigningProviderRegistry expSigningRegistry = new ProofSigningProviderRegistry(
                List.of(edProvider, mlDsaProvider), policyService, expRegistry, new SimpleMeterRegistry());

        ProofSignature dispatched = expSigningRegistry.sign(manifest, keyMeta);
        assertThat(expSigningRegistry.verify(manifest, dispatched.compactJws(), keyMeta)).isTrue();
    }

    @Test
    @DisplayName("ML-KEM-768 hybrid service encapsulates/decapsulates DEK and rejects tampered AAD or production writes")
    void mlKem768HybridEncapsulationRoundTripAndGuards() {
        CryptoAgilityProperties prodProps = new CryptoAgilityProperties();
        LocalMlKem768KeyEncapsulationService prodKem = new LocalMlKem768KeyEncapsulationService(
                new CryptoSuiteRegistry(prodProps, new SimpleMeterRegistry()));
        KeyPair recipient = prodKem.generateKeyPair();
        byte[] dek = "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8);
        byte[] aad = "tenant=1|file=100|v=1".getBytes(StandardCharsets.UTF_8);

        // Production mode fails closed
        assertThatThrownBy(() -> prodKem.encapsulateAndWrap(dek, aad, recipient.getPublic(), "kem-k1"))
                .isInstanceOf(GeneralException.class)
                .satisfies(ex -> {
                    GeneralException ge = (GeneralException) ex;
                    assertThat(ge.getResultEnum()).isEqualTo(ResultEnum.PARAM_IS_INVALID);
                    assertThat(ge.getData().toString()).contains(CryptoSuiteFailureReason.EXPERIMENTAL_NOT_ALLOWED.name());
                });

        // Experimental non-production mode performs real JEP 496 ML-KEM-768 + AES-256-GCM wrap/unwrap
        CryptoAgilityProperties expProps = new CryptoAgilityProperties();
        expProps.setProductionMode(false);
        expProps.setAllowExperimentalWrites(true);
        LocalMlKem768KeyEncapsulationService expKem = new LocalMlKem768KeyEncapsulationService(
                new CryptoSuiteRegistry(expProps, new SimpleMeterRegistry()));

        HybridKemWrappedKey wrapped = expKem.encapsulateAndWrap(dek, aad, recipient.getPublic(), "kem-k1");
        assertThat(wrapped.suiteId()).isEqualTo(CryptoSuiteIds.ML_KEM_768_DRAFT);
        assertThat(wrapped.providerId()).isEqualTo(CryptoSuiteIds.LOCAL_ML_KEM_768_PROVIDER);
        assertThat(Base64.getDecoder().decode(wrapped.kemEncapsulationBase64())).hasSize(1088);

        byte[] unwrapped = expKem.decapsulateAndUnwrap(wrapped, aad, recipient.getPrivate());
        assertThat(unwrapped).isEqualTo(dek);

        // Tampered AAD or wrong private key must fail authentication
        byte[] wrongAad = "tenant=2|file=100|v=1".getBytes(StandardCharsets.UTF_8);
        assertThatThrownBy(() -> expKem.decapsulateAndUnwrap(wrapped, wrongAad, recipient.getPrivate()))
                .isInstanceOf(GeneralException.class)
                .satisfies(ex -> assertThat(((GeneralException) ex).getResultEnum())
                        .isEqualTo(ResultEnum.FILE_RECORD_ERROR));

        KeyPair otherRecipient = expKem.generateKeyPair();
        assertThatThrownBy(() -> expKem.decapsulateAndUnwrap(wrapped, aad, otherRecipient.getPrivate()))
                .isInstanceOf(GeneralException.class)
                .satisfies(ex -> assertThat(((GeneralException) ex).getResultEnum())
                        .isEqualTo(ResultEnum.FILE_RECORD_ERROR));
    }

    @Test
    @DisplayName("Ed25519 proof signing remains default active path unaffected by ML-DSA-65 registration")
    void ed25519RemainsDefaultAndCompatible() throws Exception {
        KeyPair edPair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        ProofSigningProperties edProps = new ProofSigningProperties();
        edProps.setEnabled(true);
        edProps.setKeyId("ed-k1");
        edProps.setKeyVersion(1);
        edProps.setKeyStatus("ACTIVE");
        edProps.setPrivateKeyPkcs8(Base64.getEncoder().encodeToString(edPair.getPrivate().getEncoded()));
        edProps.setPublicKeySpki(Base64.getEncoder().encodeToString(edPair.getPublic().getEncoded()));

        ProofCanonicalizer canonicalizer = new ProofCanonicalizer();
        LocalEd25519ProofSigningProvider edProvider = new LocalEd25519ProofSigningProvider(edProps, canonicalizer);
        LocalMlDsa65ProofSigningProvider mlProvider = new LocalMlDsa65ProofSigningProvider(
                new MlDsaProofSigningProperties(), canonicalizer);
        CryptoSuiteRegistry registry = new CryptoSuiteRegistry(new CryptoAgilityProperties(), new SimpleMeterRegistry());
        CryptoSuitePolicyService policyService = mock(CryptoSuitePolicyService.class);
        when(policyService.currentPolicy()).thenReturn(new cn.flying.service.key.CryptoSuitePolicySnapshot(
                1L,
                1L,
                CryptoSuiteIds.FRAMED_AEAD_V2,
                CryptoSuiteIds.ED25519_JWS_V1,
                CryptoSuiteIds.NO_KEM_V1,
                CryptoSuiteIds.MERKLE_SHA256_V1,
                cn.flying.service.key.LocalKeyWrappingService.PROVIDER_ID,
                1,
                CryptoSuiteIds.ED25519_JWS_V1,
                CryptoSuiteIds.SIGNED_PROOF_ZIP_V2,
                CryptoSuiteIds.LOCAL_ED25519_PROVIDER,
                1));

        ProofSigningProviderRegistry signingRegistry = new ProofSigningProviderRegistry(
                List.of(edProvider, mlProvider), policyService, registry, new SimpleMeterRegistry());
        ProofSigningKeyMetadata key = signingRegistry.currentKey();
        byte[] manifest = "{\"proofId\":\"ed-1\"}".getBytes(StandardCharsets.UTF_8);
        ProofSignature signature = signingRegistry.sign(manifest, key);

        assertThat(key.algorithm()).isEqualTo("EdDSA");
        assertThat(signingRegistry.verify(manifest, signature.compactJws(), key)).isTrue();
    }

    @Test
    @DisplayName("ML-DSA-65 provider covers disabled, ephemeral dev key, mismatched pair, and malformed JWS guards")
    void mlDsa65ProviderEdgeCasesAndValidation() throws Exception {
        ProofCanonicalizer canonicalizer = new ProofCanonicalizer();
        MlDsaProofSigningProperties disabledProps = new MlDsaProofSigningProperties();
        LocalMlDsa65ProofSigningProvider disabledProvider =
                new LocalMlDsa65ProofSigningProvider(disabledProps, canonicalizer);

        assertThat(disabledProvider.diagnostics().available()).isFalse();
        assertThat(disabledProvider.diagnostics().configurationState()).isEqualTo("disabled");
        assertThatThrownBy(disabledProvider::requireExportEnabled).isInstanceOf(GeneralException.class);
        assertThatThrownBy(() -> disabledProvider.sign(null, null)).isInstanceOf(GeneralException.class);

        // Ephemeral dev key generation and caching
        MlDsaProofSigningProperties ephProps = new MlDsaProofSigningProperties();
        ephProps.setEnabled(true);
        ephProps.setKeyId("dev-pqc");
        ephProps.setKeyVersion(1);
        ephProps.setKeyStatus("ACTIVE");
        ephProps.setEphemeralDevKeyEnabled(true);
        LocalMlDsa65ProofSigningProvider ephProvider = new LocalMlDsa65ProofSigningProvider(ephProps, canonicalizer);
        ProofSigningKeyMetadata meta1 = ephProvider.currentKey();
        ProofSigningKeyMetadata meta2 = ephProvider.currentKey();
        assertThat(meta1).isEqualTo(meta2);
        byte[] payload = "{\"id\":1}".getBytes(StandardCharsets.UTF_8);
        ProofSignature sig = ephProvider.sign(payload, meta1);
        assertThat(ephProvider.verify(payload, sig.compactJws(), meta1)).isTrue();

        // Mismatched expected key during sign
        ProofSigningKeyMetadata wrongMeta = new ProofSigningKeyMetadata(
                meta1.providerId(), meta1.providerContractVersion(), meta1.signatureSuite(), meta1.proofSuite(),
                meta1.algorithm(), "other-key", 2, meta1.publicKeySpki(), meta1.publicKeyFingerprint());
        assertThatThrownBy(() -> ephProvider.sign(payload, wrongMeta)).isInstanceOf(GeneralException.class);

        // Verify malformed inputs return false cleanly
        assertThat(ephProvider.verify(null, sig.compactJws(), meta1)).isFalse();
        assertThat(ephProvider.verify(payload, "", meta1)).isFalse();
        assertThat(ephProvider.verify(payload, "only.two", meta1)).isFalse();
        assertThat(ephProvider.verify(payload, "not!b64.abc.def", meta1)).isFalse();
        assertThat(ephProvider.verify(payload, sig.compactJws(), wrongMeta)).isFalse();
        ProofSigningKeyMetadata badFpMeta = new ProofSigningKeyMetadata(
                meta1.providerId(), meta1.providerContractVersion(), meta1.signatureSuite(), meta1.proofSuite(),
                meta1.algorithm(), meta1.keyId(), meta1.keyVersion(), meta1.publicKeySpki(), "sha256:" + "0".repeat(64));
        assertThat(ephProvider.verify(payload, sig.compactJws(), badFpMeta)).isFalse();

        // Mismatched key pair and invalid base64 produce invalid_configuration diagnostic
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("ML-DSA-65");
        KeyPair pairA = kpg.generateKeyPair();
        KeyPair pairB = kpg.generateKeyPair();
        MlDsaProofSigningProperties badPairProps = new MlDsaProofSigningProperties();
        badPairProps.setEnabled(true);
        badPairProps.setKeyId("bad-pair");
        badPairProps.setKeyVersion(1);
        badPairProps.setKeyStatus("ACTIVE");
        badPairProps.setPrivateKeyPkcs8(Base64.getEncoder().encodeToString(pairA.getPrivate().getEncoded()));
        badPairProps.setPublicKeySpki(Base64.getEncoder().encodeToString(pairB.getPublic().getEncoded()));
        LocalMlDsa65ProofSigningProvider badPairProvider =
                new LocalMlDsa65ProofSigningProvider(badPairProps, canonicalizer);
        assertThat(badPairProvider.diagnostics().available()).isFalse();
        assertThat(badPairProvider.diagnostics().configurationState()).isEqualTo("invalid_configuration");

        badPairProps.setPrivateKeyPkcs8("");
        badPairProps.setPublicKeySpki("");
        assertThat(badPairProvider.diagnostics().available()).isFalse();

        badPairProps.setKeyStatus("DISABLED");
        assertThat(badPairProvider.diagnostics().available()).isFalse();
    }

    @Test
    @DisplayName("ML-KEM-768 hybrid service rejects invalid arguments, malformed envelopes, and supports empty AAD")
    void mlKem768EdgeCasesAndValidation() {
        CryptoAgilityProperties expProps = new CryptoAgilityProperties();
        expProps.setProductionMode(false);
        expProps.setAllowExperimentalWrites(true);
        LocalMlKem768KeyEncapsulationService expKem = new LocalMlKem768KeyEncapsulationService(
                new CryptoSuiteRegistry(expProps, new SimpleMeterRegistry()));
        KeyPair recipient = expKem.generateKeyPair();
        byte[] dek = "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8);

        // Null / empty AAD round-trip
        HybridKemWrappedKey noAadWrapped = expKem.encapsulateAndWrap(dek, null, recipient.getPublic(), "kem-k2");
        assertThat(expKem.decapsulateAndUnwrap(noAadWrapped, null, recipient.getPrivate())).isEqualTo(dek);

        // Invalid encapsulate arguments
        assertThatThrownBy(() -> expKem.encapsulateAndWrap(null, null, recipient.getPublic(), "kem-k2"))
                .isInstanceOf(GeneralException.class);
        assertThatThrownBy(() -> expKem.encapsulateAndWrap(dek, null, null, "kem-k2"))
                .isInstanceOf(GeneralException.class);
        assertThatThrownBy(() -> expKem.encapsulateAndWrap(dek, null, recipient.getPublic(), " "))
                .isInstanceOf(GeneralException.class);

        // Invalid decapsulate arguments and malformed envelope
        assertThatThrownBy(() -> expKem.decapsulateAndUnwrap(null, null, recipient.getPrivate()))
                .isInstanceOf(GeneralException.class);
        assertThatThrownBy(() -> expKem.decapsulateAndUnwrap(noAadWrapped, null, null))
                .isInstanceOf(GeneralException.class);

        HybridKemWrappedKey missingCipher = new HybridKemWrappedKey(
                CryptoSuiteIds.ML_KEM_768_DRAFT, CryptoSuiteIds.LOCAL_ML_KEM_768_PROVIDER,
                CryptoSuiteIds.PROVIDER_CONTRACT_V1, "kem-k2", noAadWrapped.kemEncapsulationBase64(),
                noAadWrapped.ivBase64(), "");
        assertThatThrownBy(() -> expKem.decapsulateAndUnwrap(missingCipher, null, recipient.getPrivate()))
                .isInstanceOf(GeneralException.class);

        HybridKemWrappedKey badIv = new HybridKemWrappedKey(
                CryptoSuiteIds.ML_KEM_768_DRAFT, CryptoSuiteIds.LOCAL_ML_KEM_768_PROVIDER,
                CryptoSuiteIds.PROVIDER_CONTRACT_V1, "kem-k2", noAadWrapped.kemEncapsulationBase64(),
                Base64.getEncoder().encodeToString(new byte[4]), noAadWrapped.ciphertextBase64());
        assertThatThrownBy(() -> expKem.decapsulateAndUnwrap(badIv, null, recipient.getPrivate()))
                .isInstanceOf(GeneralException.class);
    }
}
