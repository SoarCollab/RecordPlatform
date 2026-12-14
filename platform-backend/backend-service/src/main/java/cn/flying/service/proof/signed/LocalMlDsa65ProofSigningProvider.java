package cn.flying.service.proof.signed;

import cn.flying.common.constant.ResultEnum;
import cn.flying.common.exception.GeneralException;
import cn.flying.service.key.CryptoSuiteIds;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

/**
 * Experimental dual-track proof signing provider backed by JDK 25 standard JCA ML-DSA-65 (JEP 497 / FIPS 204).
 * Remains gated behind {@link cn.flying.service.key.CryptoSuiteStatus#EXPERIMENTAL} in {@code CryptoSuiteRegistry}
 * so production Ed25519 Signed Proof ZIP v2 remains untouched and 100% backward compatible.
 */
@Service
@RequiredArgsConstructor
public class LocalMlDsa65ProofSigningProvider implements ProofSigningProviderAdapter {

    public static final String JCA_ALGORITHM = "ML-DSA-65";
    public static final String JWS_ALGORITHM = "ML-DSA-65";

    private static final String ACTIVE_STATUS = "ACTIVE";
    private static final Pattern KEY_ID_PATTERN = Pattern.compile("^[A-Za-z0-9._-]{1,64}$");
    private static final Pattern SHA256_PATTERN = Pattern.compile("^sha256:[0-9a-f]{64}$");
    private static final byte[] KEY_PAIR_CHALLENGE =
            "record-platform-mldsa65-key-pair-check.v1".getBytes(StandardCharsets.UTF_8);

    private final MlDsaProofSigningProperties properties;
    private final ProofCanonicalizer canonicalizer;
    private final AtomicReference<ActiveKey> ephemeralKeyRef = new AtomicReference<>();

    /**
     * Returns the stable local ML-DSA-65 provider identity.
     */
    @Override
    public String providerId() {
        return CryptoSuiteIds.LOCAL_ML_DSA_65_PROVIDER;
    }

    /**
     * Returns the initial provider contract version.
     */
    @Override
    public int contractVersion() {
        return CryptoSuiteIds.PROVIDER_CONTRACT_V1;
    }

    /**
     * Returns the experimental ML-DSA-65 signature suite identifier.
     */
    @Override
    public String signatureSuite() {
        return CryptoSuiteIds.ML_DSA_65_DRAFT;
    }

    /**
     * Returns the versioned experimental proof suite identifier bound to ML-DSA-65.
     */
    @Override
    public Set<String> proofSuites() {
        return Set.of(CryptoSuiteIds.SIGNED_PROOF_ZIP_V2_PQC_DRAFT);
    }

    /**
     * Reports whether ML-DSA-65 signing is configured without leaking key material.
     */
    @Override
    public ProofSigningProviderDiagnostic diagnostics() {
        if (!properties.isEnabled()) {
            return new ProofSigningProviderDiagnostic(
                    providerId(), contractVersion(), signatureSuite(), proofSuites(),
                    false, "disabled");
        }
        try {
            loadActiveKey();
            return new ProofSigningProviderDiagnostic(
                    providerId(), contractVersion(), signatureSuite(), proofSuites(),
                    true, "configured");
        } catch (GeneralException exception) {
            return new ProofSigningProviderDiagnostic(
                    providerId(), contractVersion(), signatureSuite(), proofSuites(),
                    false, "invalid_configuration");
        }
    }

    /**
     * Enforces the ML-DSA-65 provider toggle.
     */
    @Override
    public void requireExportEnabled() {
        if (!properties.isEnabled()) {
            throw signingUnavailable();
        }
    }

    /**
     * Resolves and validates the active ML-DSA-65 signing key metadata.
     */
    @Override
    public ProofSigningKeyMetadata currentKey() {
        return loadActiveKey().metadata();
    }

    /**
     * Signs canonical manifest bytes into a compact JWS using JDK 25 ML-DSA-65 (JEP 497).
     */
    @Override
    public ProofSignature sign(byte[] manifest, ProofSigningKeyMetadata expectedKey) {
        if (manifest == null || manifest.length == 0 || expectedKey == null) {
            throw signingUnavailable();
        }
        ActiveKey activeKey = loadActiveKey();
        if (!activeKey.metadata().equals(expectedKey)) {
            throw new GeneralException(ResultEnum.PERMISSION_SIGNATURE_ERROR, "ML-DSA-65 证明签名 key 在签发期间发生变化");
        }
        try {
            byte[] protectedHeader = canonicalizer.canonicalBytes(new MlDsaJwsHeader(
                    JWS_ALGORITHM,
                    expectedKey.keyId(),
                    expectedKey.keyVersion(),
                    "JOSE",
                    CryptoSuiteIds.ML_DSA_65_DRAFT));
            Base64.Encoder encoder = Base64.getUrlEncoder().withoutPadding();
            String encodedHeader = encoder.encodeToString(protectedHeader);
            String encodedPayload = encoder.encodeToString(manifest);
            String signingInput = encodedHeader + "." + encodedPayload;

            Signature signature = Signature.getInstance(JCA_ALGORITHM);
            signature.initSign(activeKey.privateKey());
            signature.update(signingInput.getBytes(StandardCharsets.US_ASCII));
            String compactJws = signingInput + "." + encoder.encodeToString(signature.sign());
            return new ProofSignature(compactJws, activeKey.metadata());
        } catch (GeneralException e) {
            throw e;
        } catch (Exception e) {
            throw new GeneralException(ResultEnum.PERMISSION_SIGNATURE_ERROR, "ML-DSA-65 证明包签名失败");
        }
    }

    /**
     * Verifies a compact ML-DSA-65 JWS against the canonical manifest and persisted SPKI public key.
     */
    @Override
    public boolean verify(byte[] manifest, String compactJws, ProofSigningKeyMetadata expectedKey) {
        if (manifest == null
                || !StringUtils.hasText(compactJws)
                || expectedKey == null
                || !JWS_ALGORITHM.equals(expectedKey.algorithm())
                || !StringUtils.hasText(expectedKey.keyId())
                || !KEY_ID_PATTERN.matcher(expectedKey.keyId()).matches()
                || expectedKey.keyVersion() == null
                || expectedKey.keyVersion() <= 0
                || !StringUtils.hasText(expectedKey.publicKeyFingerprint())
                || !SHA256_PATTERN.matcher(expectedKey.publicKeyFingerprint()).matches()
                || !StringUtils.hasText(expectedKey.publicKeySpki())) {
            return false;
        }
        try {
            String[] parts = compactJws.split("\\.", -1);
            if (parts.length != 3) {
                return false;
            }
            Base64.Decoder decoder = Base64.getUrlDecoder();
            Base64.Encoder encoder = Base64.getUrlEncoder().withoutPadding();
            byte[] headerBytes = decoder.decode(parts[0]);
            byte[] payloadBytes = decoder.decode(parts[1]);
            byte[] signatureBytes = decoder.decode(parts[2]);
            byte[] expectedHeader = canonicalizer.canonicalBytes(new MlDsaJwsHeader(
                    JWS_ALGORITHM,
                    expectedKey.keyId(),
                    expectedKey.keyVersion(),
                    "JOSE",
                    CryptoSuiteIds.ML_DSA_65_DRAFT));
            if (!encoder.encodeToString(headerBytes).equals(parts[0])
                    || !encoder.encodeToString(payloadBytes).equals(parts[1])
                    || !encoder.encodeToString(signatureBytes).equals(parts[2])
                    || !MessageDigest.isEqual(headerBytes, expectedHeader)
                    || !MessageDigest.isEqual(payloadBytes, manifest)) {
                return false;
            }
            byte[] spkiBytes = Base64.getDecoder().decode(expectedKey.publicKeySpki());
            if (!sha256Prefixed(spkiBytes).equals(expectedKey.publicKeyFingerprint())) {
                return false;
            }
            PublicKey publicKey = KeyFactory.getInstance(JCA_ALGORITHM)
                    .generatePublic(new X509EncodedKeySpec(spkiBytes));
            Signature verifier = Signature.getInstance(JCA_ALGORITHM);
            verifier.initVerify(publicKey);
            verifier.update((parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII));
            return verifier.verify(signatureBytes);
        } catch (Exception e) {
            return false;
        }
    }

    private ActiveKey loadActiveKey() {
        requireExportEnabled();
        if (!ACTIVE_STATUS.equals(properties.getKeyStatus())
                || !StringUtils.hasText(properties.getKeyId())
                || !KEY_ID_PATTERN.matcher(properties.getKeyId()).matches()
                || properties.getKeyVersion() == null
                || properties.getKeyVersion() <= 0) {
            throw signingUnavailable();
        }
        if (!StringUtils.hasText(properties.getPrivateKeyPkcs8())
                || !StringUtils.hasText(properties.getPublicKeySpki())) {
            if (properties.isEphemeralDevKeyEnabled()) {
                return getOrCreateEphemeralKey();
            }
            throw signingUnavailable();
        }
        try {
            byte[] pkcs8 = Base64.getDecoder().decode(properties.getPrivateKeyPkcs8().trim());
            byte[] spki = Base64.getDecoder().decode(properties.getPublicKeySpki().trim());
            KeyFactory keyFactory = KeyFactory.getInstance(JCA_ALGORITHM);
            PrivateKey privateKey = keyFactory.generatePrivate(new PKCS8EncodedKeySpec(pkcs8));
            PublicKey publicKey = keyFactory.generatePublic(new X509EncodedKeySpec(spki));
            verifyKeyPairMatch(privateKey, publicKey);
            return buildActiveKey(privateKey, publicKey);
        } catch (GeneralException e) {
            throw e;
        } catch (Exception e) {
            throw signingUnavailable();
        }
    }

    private ActiveKey getOrCreateEphemeralKey() {
        ActiveKey existing = ephemeralKeyRef.get();
        if (existing != null
                && Objects.equals(existing.metadata().keyId(), properties.getKeyId())
                && Objects.equals(existing.metadata().keyVersion(), properties.getKeyVersion())) {
            return existing;
        }
        try {
            KeyPairGenerator kpg = KeyPairGenerator.getInstance(JCA_ALGORITHM);
            KeyPair pair = kpg.generateKeyPair();
            ActiveKey generated = buildActiveKey(pair.getPrivate(), pair.getPublic());
            return ephemeralKeyRef.compareAndSet(existing, generated) ? generated : ephemeralKeyRef.get();
        } catch (Exception e) {
            throw signingUnavailable();
        }
    }

    private ActiveKey buildActiveKey(PrivateKey privateKey, PublicKey publicKey) {
        byte[] encodedSpki = publicKey.getEncoded();
        String spkiBase64 = Base64.getEncoder().encodeToString(encodedSpki);
        ProofSigningKeyMetadata metadata = new ProofSigningKeyMetadata(
                providerId(),
                contractVersion(),
                signatureSuite(),
                CryptoSuiteIds.SIGNED_PROOF_ZIP_V2_PQC_DRAFT,
                JWS_ALGORITHM,
                properties.getKeyId(),
                properties.getKeyVersion(),
                spkiBase64,
                sha256Prefixed(encodedSpki));
        return new ActiveKey(privateKey, metadata);
    }

    private void verifyKeyPairMatch(PrivateKey privateKey, PublicKey publicKey) throws Exception {
        Signature signer = Signature.getInstance(JCA_ALGORITHM);
        signer.initSign(privateKey);
        signer.update(KEY_PAIR_CHALLENGE);
        byte[] sig = signer.sign();

        Signature verifier = Signature.getInstance(JCA_ALGORITHM);
        verifier.initVerify(publicKey);
        verifier.update(KEY_PAIR_CHALLENGE);
        if (!verifier.verify(sig)) {
            throw signingUnavailable();
        }
    }

    private String sha256Prefixed(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return "sha256:" + HexFormat.of().formatHex(md.digest(data));
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private GeneralException signingUnavailable() {
        return new GeneralException(ResultEnum.SERVICE_UNAVAILABLE, "ML-DSA-65 证明签名服务不可用或未启用");
    }

    private record ActiveKey(PrivateKey privateKey, ProofSigningKeyMetadata metadata) {
    }

    private record MlDsaJwsHeader(
            String alg,
            String kid,
            Integer keyVersion,
            String typ,
            String suite
    ) {
    }
}
