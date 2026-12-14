package cn.flying.verifier.internal;

import cn.flying.verifier.VerificationContext;
import cn.flying.verifier.contract.SignedProofBundleContract;
import cn.flying.verifier.contract.SignedProofBundleModel;
import cn.flying.verifier.crypto.CanonicalJson;
import cn.flying.verifier.crypto.ProofHashes;
import cn.flying.verifier.model.PublicSigningKey;
import cn.flying.verifier.model.VerificationCode;
import cn.flying.verifier.resolver.Resolution;
import cn.flying.verifier.resolver.ResolutionState;
import cn.flying.verifier.resolver.TrustedEvidenceLoader;

import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.Map;
import java.util.Objects;

import static cn.flying.verifier.internal.ProofValidationSupport.orEmpty;
import static cn.flying.verifier.internal.ProofValidationSupport.safeResolutionMessage;

/**
 * Validates compact EdDSA JWS formatting before key lookup and verifies the signature against a trusted key.
 */
public final class Ed25519JwsSignatureVerifier {

    private final CanonicalJson canonicalJson;

    /** Creates a compact-JWS verifier backed by the shared canonical JSON codec. */
    public Ed25519JwsSignatureVerifier(CanonicalJson canonicalJson) {
        this.canonicalJson = Objects.requireNonNull(canonicalJson);
    }

    /**
     * Validates local compact-JWS invariants first, resolves a trusted Ed25519 public key, and checks the signature.
     */
    public boolean verify(
            ParsedProofEvidence evidence,
            ParsedProofArchive archive,
            VerificationContext context,
            VerificationAccumulator checks,
            VerificationSummaryBuilder summary
    ) {
        SignedProofBundleModel.SignatureMetadata signatureMetadata =
                evidence == null || evidence.manifest() == null
                        ? null
                        : evidence.manifest().signature();
        if (signatureMetadata == null || signatureMetadata.keyVersion() == null) {
            checks.fail("signature.jws", "signature", VerificationCode.SIGNATURE_INVALID,
                    "Manifest signing metadata is missing");
            return false;
        }
        ParsedCompactJws compactJws = parseCompactJws(
                archive.required(SignedProofBundleContract.MANIFEST_ENTRY),
                archive.required(SignedProofBundleContract.SIGNATURE_ENTRY),
                signatureMetadata);
        if (compactJws == null) {
            checks.fail("signature.jws", "signature", VerificationCode.SIGNATURE_INVALID,
                    "Compact JWS structure, canonical encoding, payload, or protected header is invalid");
            return false;
        }
        Resolution<PublicSigningKey> resolution;
        try {
            resolution = context.signingKeyResolver().resolve(
                    signatureMetadata.keyId(), signatureMetadata.keyVersion());
        } catch (RuntimeException e) {
            resolution = Resolution.error("Signing key resolver failed");
        }
        if (resolution == null || resolution.state() != ResolutionState.RESOLVED || resolution.value() == null) {
            VerificationCode code = resolution != null && resolution.state() == ResolutionState.NOT_FOUND
                    ? VerificationCode.SIGNING_KEY_UNKNOWN
                    : VerificationCode.SIGNING_KEY_UNAVAILABLE;
            checks.indeterminate("signature.key", "signature", code,
                    safeResolutionMessage(resolution, "Trusted signing key is unavailable"));
            return false;
        }
        PublicSigningKey key;
        try {
            key = TrustedEvidenceLoader.validateSigningKey(resolution.value());
        } catch (IllegalArgumentException e) {
            checks.fail("signature.jws", "signature", VerificationCode.SIGNATURE_INVALID,
                    "Trusted signing key identity, fingerprint, or Ed25519 SPKI is invalid");
            return false;
        }
        boolean metadataMatches = Objects.equals(signatureMetadata.keyId(), key.keyId())
                && Objects.equals(signatureMetadata.keyVersion(), key.keyVersion())
                && Objects.equals(signatureMetadata.algorithm(), key.algorithm())
                && ProofHashes.equalsSha256(signatureMetadata.publicKeyFingerprint(), key.publicKeyFingerprint());
        boolean signatureValid = metadataMatches && verifyCompactJws(compactJws, key);
        if (signatureValid) {
            summary.keySource = key.source();
            checks.pass("signature.jws", "signature", VerificationCode.SIGNATURE_VALID,
                    "Compact EdDSA JWS, manifest payload, trusted key identity, and fingerprint are valid",
                    Map.of("keySource", orEmpty(key.source())));
        } else {
            checks.fail("signature.jws", "signature", VerificationCode.SIGNATURE_INVALID,
                    "Compact JWS, payload, trusted key identity, fingerprint, or Ed25519 signature is invalid");
        }
        return signatureValid;
    }

    /** Parses every compact-JWS property that can be rejected without resolving a trusted key. */
    private ParsedCompactJws parseCompactJws(
            byte[] manifestBytes,
            byte[] jwsEntry,
            SignedProofBundleModel.SignatureMetadata signatureMetadata
    ) {
        try {
            String compact = parseAsciiLine(jwsEntry);
            String[] parts = compact.split("\\.", -1);
            if (parts.length != 3) {
                return null;
            }
            Base64.Decoder decoder = Base64.getUrlDecoder();
            Base64.Encoder encoder = Base64.getUrlEncoder().withoutPadding();
            byte[] headerBytes = decoder.decode(parts[0]);
            byte[] payloadBytes = decoder.decode(parts[1]);
            byte[] signatureBytes = decoder.decode(parts[2]);
            if (signatureBytes.length != 64
                    || !parts[0].equals(encoder.encodeToString(headerBytes))
                    || !parts[1].equals(encoder.encodeToString(payloadBytes))
                    || !parts[2].equals(encoder.encodeToString(signatureBytes))
                    || !MessageDigest.isEqual(payloadBytes, manifestBytes)) {
                return null;
            }
            JwsHeader header = canonicalJson.read(headerBytes, JwsHeader.class);
            if (!canonicalJson.isCanonical(headerBytes, header)
                    || !"EdDSA".equals(header.alg())
                    || !"JOSE".equals(header.typ())
                    || !Objects.equals(signatureMetadata.algorithm(), header.alg())
                    || !Objects.equals(signatureMetadata.keyId(), header.kid())
                    || !Objects.equals(signatureMetadata.keyVersion(), header.keyVersion())) {
                return null;
            }
            return new ParsedCompactJws(parts[0], parts[1], parts[2]);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** Verifies the locally validated compact-JWS signature against one trusted Ed25519 key. */
    private boolean verifyCompactJws(ParsedCompactJws compactJws, PublicSigningKey key) {
        try {
            byte[] signatureBytes = Base64.getUrlDecoder().decode(compactJws.signature());
            byte[] spki = Base64.getDecoder().decode(key.publicKeySpki());
            if (!ProofHashes.equalsSha256(ProofHashes.sha256(spki), key.publicKeyFingerprint())) {
                return false;
            }
            PublicKey publicKey = KeyFactory.getInstance("Ed25519")
                    .generatePublic(new X509EncodedKeySpec(spki));
            Signature verifier = Signature.getInstance("Ed25519");
            verifier.initVerify(publicKey);
            verifier.update(compactJws.signingInput().getBytes(StandardCharsets.US_ASCII));
            return verifier.verify(signatureBytes);
        } catch (RuntimeException | java.security.GeneralSecurityException e) {
            return false;
        }
    }

    /** Parses exactly one printable ASCII line with one trailing LF. */
    private String parseAsciiLine(byte[] bytes) {
        if (bytes == null || bytes.length < 2 || bytes[bytes.length - 1] != '\n') {
            throw new IllegalArgumentException("Compact JWS must end with one LF");
        }
        for (int index = 0; index < bytes.length - 1; index++) {
            int value = Byte.toUnsignedInt(bytes[index]);
            if (value < 0x21 || value > 0x7e) {
                throw new IllegalArgumentException("Compact JWS must contain printable ASCII only");
            }
        }
        return new String(bytes, 0, bytes.length - 1, StandardCharsets.US_ASCII);
    }

    /** Strict protected JWS header. */
    private record JwsHeader(String alg, String kid, Integer keyVersion, String typ) {
    }

    /** Locally validated immutable compact-JWS segments retained until trusted-key verification. */
    private record ParsedCompactJws(String protectedHeader, String payload, String signature) {

        /** Returns the exact ASCII signing input authenticated by Ed25519. */
        private String signingInput() {
            return protectedHeader + "." + payload;
        }
    }
}
