package cn.flying.verifier.internal;

import cn.flying.verifier.VerificationContext;
import cn.flying.verifier.VerificationLimits;
import cn.flying.verifier.VerifierTestFixture;
import cn.flying.verifier.contract.SignedProofBundleContract;
import cn.flying.verifier.contract.SignedProofBundleModel;
import cn.flying.verifier.crypto.CanonicalJson;
import cn.flying.verifier.crypto.ContractRegistryFingerprint;
import cn.flying.verifier.crypto.MerkleProofs;
import cn.flying.verifier.crypto.ProofHashes;
import cn.flying.verifier.model.ChainRootEvidence;
import cn.flying.verifier.model.PublicProofStatus;
import cn.flying.verifier.model.PublicSigningKey;
import cn.flying.verifier.model.VerificationCheckStatus;
import cn.flying.verifier.model.VerificationCode;
import cn.flying.verifier.resolver.Resolution;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.time.Instant;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Targeted edge-case unit tests for internal verifier collaborators to harden branch coverage.
 */
@DisplayName("Verifier Collaborators Coverage Tests")
class VerifierCollaboratorsCoverageTest {

    @TempDir
    Path tempDir;

    private final CanonicalJson canonicalJson = new CanonicalJson();

    private SignedProofBundleModel.ContractRegistryEvidence validRegistry() {
        SignedProofBundleModel.ContractRegistryEvidence unsigned =
                new SignedProofBundleModel.ContractRegistryEvidence(
                        "record-platform-contract-registry-entry.v1",
                        null,
                        "Sharing",
                        "1.2.3",
                        "LOCAL_FISCO",
                        "fisco-chain",
                        "group0",
                        VerifierTestFixture.CONTRACT_ADDRESS,
                        "ABI-CANONICAL-JSON-SHA256-V1",
                        ProofHashes.sha256("abi"),
                        ProofHashes.sha256("art"),
                        ProofHashes.sha256("code"),
                        VerifierTestFixture.TRANSACTION_HASH,
                        10L,
                        "ACTIVE",
                        "REDEPLOY_ADDRESS",
                        "2026-07-14T00:00:00Z");
        return new SignedProofBundleModel.ContractRegistryEvidence(
                unsigned.schemaVersion(),
                ContractRegistryFingerprint.calculate(unsigned),
                unsigned.contractName(),
                unsigned.semanticVersion(),
                unsigned.chainType(),
                unsigned.chainId(),
                unsigned.groupId(),
                unsigned.contractAddress(),
                unsigned.abiFingerprintAlgorithm(),
                unsigned.abiFingerprint(),
                unsigned.artifactBytecodeSha256(),
                unsigned.onChainCodeSha256(),
                unsigned.deploymentTransactionHash(),
                unsigned.deploymentBlockNumber(),
                unsigned.status(),
                unsigned.upgradeStrategy(),
                unsigned.effectiveAt());
    }

    private ParsedProofEvidence buildBaselineEvidence(byte[] fileBytes) {
        String contentHash = ProofHashes.sha256(fileBytes);
        String sourceManifestHash = ProofHashes.sha256("src-manifest");
        String leafHash = MerkleProofs.calculateLeafHash(sourceManifestHash);
        SignedProofBundleModel.ChunkManifestEvidence chunkManifest =
                new SignedProofBundleModel.ChunkManifestEvidence(
                        SignedProofBundleContract.CHUNK_SCHEMA,
                        VerifierTestFixture.FILE_ID,
                        1,
                        contentHash,
                        "chain-1",
                        sourceManifestHash,
                        SignedProofBundleContract.SOURCE_CHUNK_MANIFEST_SCHEMA,
                        ProofHashes.HASH_ALGORITHM,
                        1024L,
                        1,
                        (long) fileBytes.length,
                        "AES-256-GCM",
                        "S3_COMPATIBLE",
                        List.of(new SignedProofBundleModel.ChunkEvidence(
                                0, contentHash, ProofHashes.sha256("cipher0"),
                                fileBytes.length, "tenant/p/0", ProofHashes.HASH_ALGORITHM)));
        SignedProofBundleModel.MerkleProofEvidence merkle =
                new SignedProofBundleModel.MerkleProofEvidence(
                        SignedProofBundleContract.MERKLE_SCHEMA,
                        "MANIFEST_HASH",
                        sourceManifestHash,
                        MerkleProofs.PROOF_ALGORITHM,
                        leafHash,
                        leafHash,
                        0,
                        List.of());
        SignedProofBundleModel.BlockchainReceiptEvidence receipt =
                new SignedProofBundleModel.BlockchainReceiptEvidence(
                        SignedProofBundleContract.CHAIN_SCHEMA,
                        "chain-1",
                        null,
                        VerifierTestFixture.TRANSACTION_HASH,
                        leafHash,
                        "CHAIN_WRITE",
                        validRegistry());
        SignedProofBundleModel.SignatureMetadata sigMeta =
                new SignedProofBundleModel.SignatureMetadata(
                        "EdDSA",
                        VerifierTestFixture.KEY_ID,
                        1,
                        ProofHashes.sha256("pub"),
                        "/api/v1/public/proof-keys/" + VerifierTestFixture.KEY_ID + "/versions/1");
        SignedProofBundleModel.Manifest manifest = new SignedProofBundleModel.Manifest(
                SignedProofBundleContract.MANIFEST_SCHEMA,
                VerifierTestFixture.PROOF_ID,
                VerifierTestFixture.FILE_ID,
                1,
                "leaf-1",
                VerifierTestFixture.BATCH_NO,
                "2026-07-14T00:00:00Z",
                "ACTIVE",
                "/api/v1/public/proofs/" + VerifierTestFixture.PROOF_ID + "/status",
                sigMeta,
                List.of());
        return new ParsedProofEvidence(
                manifest,
                chunkManifest,
                merkle,
                receipt,
                SignedProofBundleContract.expectedVerificationPolicy(),
                (contentHash + "\n").getBytes(StandardCharsets.UTF_8));
    }

    @Test
    @DisplayName("ProofValidationSupport handles timestamp comparisons, bounded messages, and control chars")
    void proofValidationSupportEdges() {
        Instant now = Instant.parse("2026-12-01T00:00:00Z");
        assertThat(ProofValidationSupport.effectiveAtValid("2026-11-30T23:59:59Z", now)).isTrue();
        assertThat(ProofValidationSupport.effectiveAtValid("2026-12-02T00:00:00Z", now)).isFalse();
        assertThat(ProofValidationSupport.effectiveAtValid("not-a-timestamp", now)).isFalse();
        assertThat(ProofValidationSupport.effectiveAtValid("2026-11-30T23:59:59Z", null)).isFalse();

        assertThat(ProofValidationSupport.sameInstant(
                "2026-12-01T02:00:00+02:00", "2026-12-01T00:00:00Z")).isTrue();
        assertThat(ProofValidationSupport.sameInstant("bad", "2026-12-01T00:00:00Z")).isFalse();
        assertThat(ProofValidationSupport.sameInstant(null, "2026-12-01T00:00:00Z")).isFalse();
        assertThat(ProofValidationSupport.sameInstant("2026-12-01T00:00:00Z", "not-date")).isFalse();

        assertThat(ProofValidationSupport.safeResolutionMessage(null, "fallback")).isEqualTo("fallback");
        assertThat(ProofValidationSupport.safeResolutionMessage(Resolution.error("   "), "fallback"))
                .isEqualTo("fallback");
        String longMsg = "x".repeat(300);
        assertThat(ProofValidationSupport.safeResolutionMessage(Resolution.error(longMsg), "fallback"))
                .hasSize(256);
        assertThat(ProofValidationSupport.safeResolutionMessage(Resolution.error(" short "), "fallback"))
                .isEqualTo("short");

        assertThat(ProofValidationSupport.containsControlCharacter("ok-text")).isFalse();
        assertThat(ProofValidationSupport.containsControlCharacter("bad\ntext")).isTrue();
        assertThat(ProofValidationSupport.containsControlCharacter(null)).isFalse();
        assertThat(ProofValidationSupport.hasBoundedText("abc", 10)).isTrue();
        assertThat(ProofValidationSupport.hasBoundedText("toolong", 3)).isFalse();
        assertThat(ProofValidationSupport.hasBoundedText("   ", 10)).isFalse();
        assertThat(ProofValidationSupport.hasBoundedText(null, 10)).isFalse();
        assertThat(ProofValidationSupport.orEmpty(null)).isEmpty();
        assertThat(ProofValidationSupport.matches(ProofValidationSupport.TRANSACTION_HASH, "a".repeat(64))).isTrue();
        assertThat(ProofValidationSupport.matches(ProofValidationSupport.TRANSACTION_HASH, null)).isFalse();
    }

    @Test
    @DisplayName("Ed25519JwsSignatureVerifier rejects malformed JWS, throwing/missing resolvers, and invalid keys")
    void signatureVerifierFailureModes() throws Exception {
        Ed25519JwsSignatureVerifier verifier = new Ed25519JwsSignatureVerifier(canonicalJson);
        VerificationSummaryBuilder summary = new VerificationSummaryBuilder();

        // Missing signature metadata
        SignedProofBundleModel.Manifest noSigMeta = new SignedProofBundleModel.Manifest(
                null, null, null, null, null, null, null, null, null, null, List.of());
        ParsedProofEvidence noSigEvidence = new ParsedProofEvidence(noSigMeta, null, null, null, null, new byte[0]);
        ParsedProofArchive archive = new ParsedProofArchive(Map.of(
                SignedProofBundleContract.MANIFEST_ENTRY, "{}".getBytes(StandardCharsets.UTF_8),
                SignedProofBundleContract.SIGNATURE_ENTRY, "a.b.c\n".getBytes(StandardCharsets.UTF_8)));
        assertThat(verifier.verify(noSigEvidence, archive, VerificationContext.offline(),
                new VerificationAccumulator(), summary)).isFalse();

        // Build valid signed manifest + JWS, then test resolver & header mutations
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("Ed25519");
        KeyPair kp = kpg.generateKeyPair();
        String fp = ProofHashes.sha256(kp.getPublic().getEncoded());
        SignedProofBundleModel.SignatureMetadata sigMeta = new SignedProofBundleModel.SignatureMetadata(
                "EdDSA", "k1", 1, fp, "/api/v1/public/proof-keys/k1/versions/1");
        byte[] manifestBytes = canonicalJson.canonicalBytes(Map.of("schemaVersion", "test"));
        String protectedB64 = Base64.getUrlEncoder().withoutPadding().encodeToString(
                canonicalJson.canonicalBytes(Map.of("alg", "EdDSA", "keyVersion", 1, "kid", "k1", "typ", "JOSE")));
        String payloadB64 = Base64.getUrlEncoder().withoutPadding().encodeToString(manifestBytes);
        byte[] signingInput = (protectedB64 + "." + payloadB64).getBytes(StandardCharsets.US_ASCII);
        Signature sig = Signature.getInstance("Ed25519");
        sig.initSign(kp.getPrivate());
        sig.update(signingInput);
        String jws = protectedB64 + "." + payloadB64 + "."
                + Base64.getUrlEncoder().withoutPadding().encodeToString(sig.sign()) + "\n";

        SignedProofBundleModel.Manifest manifest = new SignedProofBundleModel.Manifest(
                null, null, null, null, null, null, null, null, null, sigMeta, List.of());
        ParsedProofEvidence evidence = new ParsedProofEvidence(manifest, null, null, null, null, new byte[0]);
        ParsedProofArchive signedArchive = new ParsedProofArchive(Map.of(
                SignedProofBundleContract.MANIFEST_ENTRY, manifestBytes,
                SignedProofBundleContract.SIGNATURE_ENTRY, jws.getBytes(StandardCharsets.UTF_8)));

        // Non-LF or non-printable ASCII JWS -> SIGNATURE_INVALID
        for (byte[] badSig : List.of(
                "abc".getBytes(StandardCharsets.UTF_8),
                "a b.c.d\n".getBytes(StandardCharsets.UTF_8),
                "a.b\n".getBytes(StandardCharsets.UTF_8),
                (protectedB64 + "." + payloadB64 + ".YWJj\n").getBytes(StandardCharsets.UTF_8))) {
            ParsedProofArchive badArch = new ParsedProofArchive(Map.of(
                    SignedProofBundleContract.MANIFEST_ENTRY, manifestBytes,
                    SignedProofBundleContract.SIGNATURE_ENTRY, badSig));
            assertThat(verifier.verify(evidence, badArch, VerificationContext.offline(),
                    new VerificationAccumulator(), summary)).isFalse();
        }

        // Resolver throws runtime -> SIGNING_KEY_UNAVAILABLE
        VerificationContext throwingCtx = new VerificationContext(
                VerificationLimits.defaults(),
                (id, ver) -> {
                    throw new IllegalStateException("boom");
                },
                null,
                null,
                null);
        assertThat(verifier.verify(evidence, signedArchive, throwingCtx,
                new VerificationAccumulator(), summary)).isFalse();

        // Resolver returns NOT_FOUND -> SIGNING_KEY_UNKNOWN
        VerificationContext notFoundCtx = new VerificationContext(
                VerificationLimits.defaults(),
                (id, ver) -> Resolution.notFound("unknown key"),
                null,
                null,
                null);
        assertThat(verifier.verify(evidence, signedArchive, notFoundCtx,
                new VerificationAccumulator(), summary)).isFalse();

        // Invalid SPKI -> SIGNATURE_INVALID
        PublicSigningKey invalidKey = new PublicSigningKey(
                "k1", 1, "EdDSA", "not-base64!!!", fp, "test");
        assertThat(verifier.verify(evidence, signedArchive,
                new VerificationContext(VerificationLimits.defaults(),
                        (id, ver) -> Resolution.resolved(invalidKey), null, null, null),
                new VerificationAccumulator(), summary)).isFalse();

        // Mismatched keyId -> SIGNATURE_INVALID
        PublicSigningKey mismatchedKey = new PublicSigningKey(
                "k2", 1, "EdDSA", Base64.getEncoder().encodeToString(kp.getPublic().getEncoded()), fp, "test");
        assertThat(verifier.verify(evidence, signedArchive,
                new VerificationContext(VerificationLimits.defaults(),
                        (id, ver) -> Resolution.resolved(mismatchedKey), null, null, null),
                new VerificationAccumulator(), summary)).isFalse();

        // Valid key -> PASS
        PublicSigningKey validKey = new PublicSigningKey(
                "k1", 1, "EdDSA", Base64.getEncoder().encodeToString(kp.getPublic().getEncoded()), fp, "test");
        VerificationAccumulator passChecks = new VerificationAccumulator();
        assertThat(verifier.verify(evidence, signedArchive,
                new VerificationContext(VerificationLimits.defaults(),
                        (id, ver) -> Resolution.resolved(validKey), null, null, null),
                passChecks, summary)).isTrue();
        assertThat(passChecks.checks()).anyMatch(c -> c.code() == VerificationCode.SIGNATURE_VALID);
    }

    @Test
    @DisplayName("OriginalFileContentVerifier exercises per-field chunk manifest and file validation failure branches")
    void originalFileVerifierEdges() throws Exception {
        OriginalFileContentVerifier verifier = new OriginalFileContentVerifier();
        byte[] content = "hello verifier bytes".getBytes(StandardCharsets.UTF_8);
        ParsedProofEvidence base = buildBaselineEvidence(content);
        Path realFile = tempDir.resolve("real.txt");
        Files.write(realFile, content);

        // 1. Symlink rejected after valid chunk manifest shape
        Path linkFile = tempDir.resolve("link.txt");
        Files.createSymbolicLink(linkFile, realFile);
        VerificationAccumulator symlinkChecks = new VerificationAccumulator();
        verifier.verify(linkFile, base, VerificationLimits.defaults(), symlinkChecks, new VerificationSummaryBuilder());
        assertThat(symlinkChecks.checks()).anyMatch(c -> c.code() == VerificationCode.VERIFICATION_IO_ERROR);

        // 2. Null path rejected
        VerificationAccumulator nullPathChecks = new VerificationAccumulator();
        verifier.verify(null, base, VerificationLimits.defaults(), nullPathChecks, new VerificationSummaryBuilder());
        assertThat(nullPathChecks.checks()).anyMatch(c -> c.code() == VerificationCode.VERIFICATION_IO_ERROR);

        // 3. Per-field ChunkManifestEvidence mutations to hit every && branch
        SignedProofBundleModel.ChunkManifestEvidence cm = base.chunkManifest();
        SignedProofBundleModel.ChunkEvidence c0 = cm.chunks().get(0);
        List<SignedProofBundleModel.ChunkManifestEvidence> badManifests = List.of(
                new SignedProofBundleModel.ChunkManifestEvidence("bad-schema", cm.fileId(), cm.fileVersion(),
                        cm.contentHash(), cm.chainRecordId(), cm.manifestHash(), cm.sourceSchema(),
                        cm.hashAlgorithm(), cm.chunkSize(), cm.chunkCount(), cm.totalSize(),
                        cm.encryptionAlgorithm(), cm.storageBackend(), cm.chunks()),
                new SignedProofBundleModel.ChunkManifestEvidence(cm.schemaVersion(), "other-file", cm.fileVersion(),
                        cm.contentHash(), cm.chainRecordId(), cm.manifestHash(), cm.sourceSchema(),
                        cm.hashAlgorithm(), cm.chunkSize(), cm.chunkCount(), cm.totalSize(),
                        cm.encryptionAlgorithm(), cm.storageBackend(), cm.chunks()),
                new SignedProofBundleModel.ChunkManifestEvidence(cm.schemaVersion(), cm.fileId(), 99,
                        cm.contentHash(), cm.chainRecordId(), cm.manifestHash(), cm.sourceSchema(),
                        cm.hashAlgorithm(), cm.chunkSize(), cm.chunkCount(), cm.totalSize(),
                        cm.encryptionAlgorithm(), cm.storageBackend(), cm.chunks()),
                new SignedProofBundleModel.ChunkManifestEvidence(cm.schemaVersion(), cm.fileId(), cm.fileVersion(),
                        "bad", cm.chainRecordId(), cm.manifestHash(), cm.sourceSchema(),
                        cm.hashAlgorithm(), cm.chunkSize(), cm.chunkCount(), cm.totalSize(),
                        cm.encryptionAlgorithm(), cm.storageBackend(), cm.chunks()),
                new SignedProofBundleModel.ChunkManifestEvidence(cm.schemaVersion(), cm.fileId(), cm.fileVersion(),
                        cm.contentHash(), " ", cm.manifestHash(), cm.sourceSchema(),
                        cm.hashAlgorithm(), cm.chunkSize(), cm.chunkCount(), cm.totalSize(),
                        cm.encryptionAlgorithm(), cm.storageBackend(), cm.chunks()),
                new SignedProofBundleModel.ChunkManifestEvidence(cm.schemaVersion(), cm.fileId(), cm.fileVersion(),
                        cm.contentHash(), cm.chainRecordId(), cm.manifestHash(), "bad-src",
                        cm.hashAlgorithm(), cm.chunkSize(), cm.chunkCount(), cm.totalSize(),
                        cm.encryptionAlgorithm(), cm.storageBackend(), cm.chunks()),
                new SignedProofBundleModel.ChunkManifestEvidence(cm.schemaVersion(), cm.fileId(), cm.fileVersion(),
                        cm.contentHash(), cm.chainRecordId(), cm.manifestHash(), cm.sourceSchema(),
                        "MD5", cm.chunkSize(), cm.chunkCount(), cm.totalSize(),
                        cm.encryptionAlgorithm(), cm.storageBackend(), cm.chunks()),
                new SignedProofBundleModel.ChunkManifestEvidence(cm.schemaVersion(), cm.fileId(), cm.fileVersion(),
                        cm.contentHash(), cm.chainRecordId(), cm.manifestHash(), cm.sourceSchema(),
                        cm.hashAlgorithm(), 0L, cm.chunkCount(), cm.totalSize(),
                        cm.encryptionAlgorithm(), cm.storageBackend(), cm.chunks()),
                new SignedProofBundleModel.ChunkManifestEvidence(cm.schemaVersion(), cm.fileId(), cm.fileVersion(),
                        cm.contentHash(), cm.chainRecordId(), cm.manifestHash(), cm.sourceSchema(),
                        cm.hashAlgorithm(), cm.chunkSize(), 0, cm.totalSize(),
                        cm.encryptionAlgorithm(), cm.storageBackend(), cm.chunks()),
                new SignedProofBundleModel.ChunkManifestEvidence(cm.schemaVersion(), cm.fileId(), cm.fileVersion(),
                        cm.contentHash(), cm.chainRecordId(), cm.manifestHash(), cm.sourceSchema(),
                        cm.hashAlgorithm(), cm.chunkSize(), 2, cm.totalSize(),
                        cm.encryptionAlgorithm(), cm.storageBackend(), cm.chunks()),
                new SignedProofBundleModel.ChunkManifestEvidence(cm.schemaVersion(), cm.fileId(), cm.fileVersion(),
                        cm.contentHash(), cm.chainRecordId(), cm.manifestHash(), cm.sourceSchema(),
                        cm.hashAlgorithm(), cm.chunkSize(), cm.chunkCount(), cm.totalSize() + 1,
                        cm.encryptionAlgorithm(), cm.storageBackend(), cm.chunks()),
                new SignedProofBundleModel.ChunkManifestEvidence(cm.schemaVersion(), cm.fileId(), cm.fileVersion(),
                        cm.contentHash(), cm.chainRecordId(), cm.manifestHash(), cm.sourceSchema(),
                        cm.hashAlgorithm(), cm.chunkSize(), cm.chunkCount(), cm.totalSize(),
                        cm.encryptionAlgorithm(), cm.storageBackend(),
                        List.of(new SignedProofBundleModel.ChunkEvidence(
                                1, c0.plainHash(), c0.cipherHash(), c0.size(), c0.objectPath(), c0.checksumAlgorithm()))),
                new SignedProofBundleModel.ChunkManifestEvidence(cm.schemaVersion(), cm.fileId(), cm.fileVersion(),
                        cm.contentHash(), cm.chainRecordId(), cm.manifestHash(), cm.sourceSchema(),
                        cm.hashAlgorithm(), cm.chunkSize(), cm.chunkCount(), cm.totalSize(),
                        cm.encryptionAlgorithm(), cm.storageBackend(),
                        List.of(new SignedProofBundleModel.ChunkEvidence(
                                0, "bad", c0.cipherHash(), c0.size(), c0.objectPath(), c0.checksumAlgorithm()))),
                new SignedProofBundleModel.ChunkManifestEvidence(cm.schemaVersion(), cm.fileId(), cm.fileVersion(),
                        cm.contentHash(), cm.chainRecordId(), cm.manifestHash(), cm.sourceSchema(),
                        cm.hashAlgorithm(), cm.chunkSize(), cm.chunkCount(), cm.totalSize(),
                        cm.encryptionAlgorithm(), cm.storageBackend(),
                        List.of(new SignedProofBundleModel.ChunkEvidence(
                                0, c0.plainHash(), c0.cipherHash(), c0.size(), "bad\npath", c0.checksumAlgorithm())))
        );
        for (SignedProofBundleModel.ChunkManifestEvidence mutated : badManifests) {
            ParsedProofEvidence pe = new ParsedProofEvidence(
                    base.manifest(), mutated, base.merkleProof(), base.chainReceipt(), base.policy(),
                    base.fileHashBytes());
            VerificationAccumulator acc = new VerificationAccumulator();
            verifier.verify(realFile, pe, VerificationLimits.defaults(), acc, new VerificationSummaryBuilder());
            assertThat(acc.checks()).anyMatch(c -> c.code() == VerificationCode.CHUNK_MANIFEST_INVALID);
        }
    }

    @Test
    @DisplayName("MerkleAndChainTrustVerifier exercises registry, receipt, status, and live chain edge cases")
    void merkleAndChainVerifierEdges() {
        MerkleAndChainTrustVerifier verifier = new MerkleAndChainTrustVerifier();
        byte[] content = "chain trust bytes".getBytes(StandardCharsets.UTF_8);
        ParsedProofEvidence base = buildBaselineEvidence(content);
        Instant now = VerifierTestFixture.NOW;

        // 1. Null chainReceipt fails both receipt and registry checks
        ParsedProofEvidence noReceipt = new ParsedProofEvidence(
                base.manifest(), base.chunkManifest(), base.merkleProof(), null, base.policy(),
                base.fileHashBytes());
        VerificationAccumulator noReceiptChecks = new VerificationAccumulator();
        verifier.verifyLocal(noReceipt, VerificationLimits.defaults(), noReceiptChecks,
                new VerificationSummaryBuilder(), now);
        assertThat(noReceiptChecks.checks()).anyMatch(c -> c.code() == VerificationCode.CHAIN_RECEIPT_INVALID);
        assertThat(noReceiptChecks.checks()).anyMatch(c -> c.code() == VerificationCode.CONTRACT_REGISTRY_INVALID);

        // 2. Bad Merkle proof path (wrong direction + leftover index) & BESU registry with groupId rejected
        SignedProofBundleModel.MerkleProofEvidence badPath = new SignedProofBundleModel.MerkleProofEvidence(
                SignedProofBundleContract.MERKLE_SCHEMA,
                "MANIFEST_HASH",
                base.chunkManifest().manifestHash(),
                MerkleProofs.PROOF_ALGORITHM,
                base.merkleProof().merkleRoot(),
                base.merkleProof().leafHash(),
                0,
                List.of(new SignedProofBundleModel.ProofNode(MerkleProofs.LEFT, "a".repeat(64))));
        SignedProofBundleModel.ContractRegistryEvidence r = validRegistry();
        SignedProofBundleModel.ContractRegistryEvidence besuWithGroup =
                new SignedProofBundleModel.ContractRegistryEvidence(
                        r.schemaVersion(), r.registryFingerprint(), r.contractName(), r.semanticVersion(),
                        "BSN_BESU", r.chainId(), "unexpected-group", r.contractAddress(),
                        r.abiFingerprintAlgorithm(), r.abiFingerprint(), r.artifactBytecodeSha256(),
                        r.onChainCodeSha256(), r.deploymentTransactionHash(), r.deploymentBlockNumber(),
                        r.status(), r.upgradeStrategy(), r.effectiveAt());
        ParsedProofEvidence badLocal = new ParsedProofEvidence(
                base.manifest(), base.chunkManifest(), badPath,
                new SignedProofBundleModel.BlockchainReceiptEvidence(
                        SignedProofBundleContract.CHAIN_SCHEMA, "chain-1", "invalid-tx",
                        null, "bad-root", "UNKNOWN_SOURCE", besuWithGroup),
                base.policy(), base.fileHashBytes());
        VerificationAccumulator badLocalChecks = new VerificationAccumulator();
        verifier.verifyLocal(badLocal, VerificationLimits.defaults(), badLocalChecks,
                new VerificationSummaryBuilder(), now);
        assertThat(badLocalChecks.checks()).anyMatch(c -> c.code() == VerificationCode.MERKLE_PROOF_INVALID);
        assertThat(badLocalChecks.checks()).anyMatch(c -> c.code() == VerificationCode.CONTRACT_REGISTRY_INVALID);

        // 3. Online status variants (REVOKED, SUPERSEDED, INVALID, unknown, identity mismatch)
        for (String statusVal : List.of("REVOKED", "SUPERSEDED", "INVALID", "WEIRD")) {
            PublicProofStatus status = new PublicProofStatus(
                    VerifierTestFixture.PROOF_ID,
                    statusVal,
                    "1",
                    "ACTIVE",
                    VerifierTestFixture.KEY_ID,
                    1,
                    null,
                    base.manifest().issuedAt(),
                    "2026-07-14T12:00:00Z",
                    "status-source");
            VerificationContext ctx = new VerificationContext(
                    VerificationLimits.defaults(),
                    null,
                    id -> Resolution.resolved(status),
                    q -> Resolution.resolved(new ChainRootEvidence(
                            ChainRootEvidence.SCHEMA_VERSION,
                            r.chainType(), r.chainId(), r.groupId(), r.contractAddress(),
                            VerifierTestFixture.BATCH_NO,
                            base.chainReceipt().batchChainRoot(),
                            base.chainReceipt().batchTransactionHash(),
                            101L,
                            "live-source")),
                    null);
            VerificationAccumulator onlineChecks = new VerificationAccumulator();
            verifier.verifyOnlineStatusAndChain(base, ctx, onlineChecks, new VerificationSummaryBuilder(), now);
            assertThat(onlineChecks.checks()).anyMatch(c -> c.code() == VerificationCode.LIVE_CHAIN_MATCH);
        }

        // 4. Null registry disables live chain lookup + throwing resolvers produce INDETERMINATE
        ParsedProofEvidence noRegOnline = new ParsedProofEvidence(
                base.manifest(), base.chunkManifest(), base.merkleProof(),
                new SignedProofBundleModel.BlockchainReceiptEvidence(
                        SignedProofBundleContract.CHAIN_SCHEMA, "chain-1", null,
                        VerifierTestFixture.TRANSACTION_HASH, base.chainReceipt().batchChainRoot(),
                        "CHAIN_WRITE", null),
                base.policy(), base.fileHashBytes());
        VerificationContext throwingCtx = new VerificationContext(
                VerificationLimits.defaults(),
                null,
                id -> {
                    throw new IllegalStateException("status down");
                },
                null,
                null);
        VerificationAccumulator thrownChecks = new VerificationAccumulator();
        verifier.verifyOnlineStatusAndChain(noRegOnline, throwingCtx, thrownChecks,
                new VerificationSummaryBuilder(), now);
        assertThat(thrownChecks.checks()).anyMatch(c -> c.code() == VerificationCode.STATUS_UNAVAILABLE);
        assertThat(thrownChecks.checks()).anyMatch(c -> c.code() == VerificationCode.LIVE_CHAIN_UNKNOWN);
    }

    @Test
    @DisplayName("OriginalFileContentVerifier validates file limits, sizes, chunk digests, and file.hash format")
    void originalFileVerifierFileContentAndHashEdges() throws Exception {
        OriginalFileContentVerifier verifier = new OriginalFileContentVerifier();
        byte[] content = "hello verifier bytes".getBytes(StandardCharsets.UTF_8);
        ParsedProofEvidence base = buildBaselineEvidence(content);
        Path realFile = tempDir.resolve("content.txt");
        Files.write(realFile, content);

        // 1. File exceeds configured maxOriginalFileBytes -> FILE_TOO_LARGE
        VerificationLimits tinyLimit = new VerificationLimits(
                5L, 1024 * 1024L, 1024 * 1024, 1024 * 1024, 64, 64);
        VerificationAccumulator tooLargeChecks = new VerificationAccumulator();
        verifier.verify(realFile, base, tinyLimit, tooLargeChecks, new VerificationSummaryBuilder());
        assertThat(tooLargeChecks.checks()).anyMatch(c -> c.code() == VerificationCode.FILE_TOO_LARGE);

        // 2. File size mismatch -> FILE_HASH_MISMATCH
        Path wrongSizeFile = tempDir.resolve("wrong-size.txt");
        Files.writeString(wrongSizeFile, "tiny");
        VerificationAccumulator sizeChecks = new VerificationAccumulator();
        verifier.verify(wrongSizeFile, base, VerificationLimits.defaults(), sizeChecks, new VerificationSummaryBuilder());
        assertThat(sizeChecks.checks()).anyMatch(c -> c.code() == VerificationCode.FILE_HASH_MISMATCH);

        // 3. Same size but wrong bytes -> FILE_HASH_MISMATCH & CHUNK_HASH_MISMATCH
        Path badBytesFile = tempDir.resolve("bad-bytes.txt");
        Files.write(badBytesFile, "Xello verifier bytes".getBytes(StandardCharsets.UTF_8));
        VerificationAccumulator hashChecks = new VerificationAccumulator();
        verifier.verify(badBytesFile, base, VerificationLimits.defaults(), hashChecks, new VerificationSummaryBuilder());
        assertThat(hashChecks.checks()).anyMatch(c -> c.code() == VerificationCode.FILE_HASH_MISMATCH);
        assertThat(hashChecks.checks()).anyMatch(c -> c.code() == VerificationCode.CHUNK_HASH_MISMATCH);

        // 4. Malformed file.hash entry (missing LF, non-ASCII, invalid hex, bad length)
        for (byte[] badEntry : List.of(
                new byte[]{1, 2, 3},
                (ProofHashes.sha256(content) + "X").getBytes(StandardCharsets.UTF_8),
                ("sha256:" + "\u00e9" + "a".repeat(62) + "\n").getBytes(StandardCharsets.UTF_8),
                ("sha256:" + "z".repeat(64) + "\n").getBytes(StandardCharsets.UTF_8)
        )) {
            ParsedProofEvidence badHashEvidence = new ParsedProofEvidence(
                    base.manifest(), base.chunkManifest(), base.merkleProof(),
                    base.chainReceipt(), base.policy(), badEntry);
            VerificationAccumulator entryChecks = new VerificationAccumulator();
            verifier.verify(realFile, badHashEvidence, VerificationLimits.defaults(),
                    entryChecks, new VerificationSummaryBuilder());
            assertThat(entryChecks.checks()).anyMatch(c -> c.code() == VerificationCode.CHUNK_MANIFEST_INVALID);
        }

        // 5. Chunk sum mismatch when actual file has trailing byte compared to chunk size sum
        SignedProofBundleModel.ChunkManifestEvidence baseCm = base.chunkManifest();
        SignedProofBundleModel.ChunkManifestEvidence shortChunkManifest = new SignedProofBundleModel.ChunkManifestEvidence(
                baseCm.schemaVersion(), baseCm.fileId(), baseCm.fileVersion(),
                baseCm.contentHash(), baseCm.chainRecordId(), baseCm.manifestHash(), baseCm.sourceSchema(),
                baseCm.hashAlgorithm(), baseCm.chunkSize(), 1, (long) content.length,
                baseCm.encryptionAlgorithm(), baseCm.storageBackend(),
                List.of(new SignedProofBundleModel.ChunkEvidence(
                        0, baseCm.chunks().get(0).plainHash(), baseCm.chunks().get(0).cipherHash(),
                        content.length - 1, baseCm.chunks().get(0).objectPath(), ProofHashes.HASH_ALGORITHM)));
        VerificationAccumulator trailChecks = new VerificationAccumulator();
        verifier.verify(realFile, new ParsedProofEvidence(
                base.manifest(), shortChunkManifest, base.merkleProof(), base.chainReceipt(),
                base.policy(), base.fileHashBytes()),
                VerificationLimits.defaults(), trailChecks, new VerificationSummaryBuilder());
        assertThat(trailChecks.checks()).anyMatch(c -> c.code() == VerificationCode.CHUNK_MANIFEST_INVALID);
    }

    @Test
    @DisplayName("ProofBundleEvidenceValidator & MerkleAndChainTrustVerifier handle non-canonical JSON, bad Merkle fields, and status identity mismatch")
    void merkleAndEvidenceValidatorAdditionalEdges() {
        byte[] content = "additional validator bytes".getBytes(StandardCharsets.UTF_8);
        ParsedProofEvidence base = buildBaselineEvidence(content);
        Instant now = VerifierTestFixture.NOW;

        // ProofBundleEvidenceValidator canonical & parse error paths
        ProofBundleEvidenceValidator evidenceValidator = new ProofBundleEvidenceValidator(canonicalJson);
        Map<String, byte[]> entries = new LinkedHashMap<>();
        String manifestJson = new String(canonicalJson.canonicalBytes(base.manifest()), StandardCharsets.UTF_8);
        entries.put(SignedProofBundleContract.MANIFEST_ENTRY,
                (" " + manifestJson).getBytes(StandardCharsets.UTF_8));
        entries.put(SignedProofBundleContract.CHUNK_MANIFEST_ENTRY, canonicalJson.canonicalBytes(base.chunkManifest()));
        entries.put(SignedProofBundleContract.MERKLE_PROOF_ENTRY, canonicalJson.canonicalBytes(base.merkleProof()));
        entries.put(SignedProofBundleContract.BLOCKCHAIN_RECEIPT_ENTRY, canonicalJson.canonicalBytes(base.chainReceipt()));
        entries.put(SignedProofBundleContract.VERIFICATION_POLICY_ENTRY, canonicalJson.canonicalBytes(base.policy()));
        entries.put(SignedProofBundleContract.FILE_HASH_ENTRY, base.fileHashBytes());
        entries.put(SignedProofBundleContract.README_ENTRY, "README".getBytes(StandardCharsets.UTF_8));
        entries.put(SignedProofBundleContract.SIGNATURE_ENTRY, "sig".getBytes(StandardCharsets.UTF_8));
        ParsedProofArchive nonCanonicalArchive = new ParsedProofArchive(entries);
        VerificationAccumulator canonicalChecks = new VerificationAccumulator();
        evidenceValidator.parseAndValidate(nonCanonicalArchive, canonicalChecks, new VerificationSummaryBuilder(), now);
        assertThat(canonicalChecks.checks()).anyMatch(c -> c.code() == VerificationCode.JSON_NON_CANONICAL);

        Map<String, byte[]> brokenEntries = new LinkedHashMap<>(entries);
        brokenEntries.put(SignedProofBundleContract.MANIFEST_ENTRY, "{broken".getBytes(StandardCharsets.UTF_8));
        ParsedProofArchive brokenArchive = new ParsedProofArchive(brokenEntries);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> evidenceValidator.parseAndValidate(
                brokenArchive, new VerificationAccumulator(), new VerificationSummaryBuilder(), now))
                .isInstanceOf(ProofFormatException.class);

        // MerkleAndChainTrustVerifier invalid merkle variants & identity mismatch in online status
        MerkleAndChainTrustVerifier merkleVerifier = new MerkleAndChainTrustVerifier();
        SignedProofBundleModel.MerkleProofEvidence m = base.merkleProof();
        SignedProofBundleModel.MerkleProofEvidence wrongTarget = new SignedProofBundleModel.MerkleProofEvidence(
                m.schemaVersion(), "OTHER_TARGET", m.evidenceHash(), m.proofAlgorithm(),
                m.merkleRoot(), m.leafHash(), 0, List.of());
        SignedProofBundleModel.MerkleProofEvidence wrongDigest = new SignedProofBundleModel.MerkleProofEvidence(
                m.schemaVersion(), m.evidenceType(), "sha256:" + "0".repeat(64), m.proofAlgorithm(),
                m.merkleRoot(), m.leafHash(), 0, List.of());
        SignedProofBundleModel.MerkleProofEvidence wrongAlg = new SignedProofBundleModel.MerkleProofEvidence(
                m.schemaVersion(), m.evidenceType(), m.evidenceHash(), "BAD_ALG",
                m.merkleRoot(), m.leafHash(), 0, List.of());
        for (SignedProofBundleModel.MerkleProofEvidence badMerkle : List.of(wrongTarget, wrongDigest, wrongAlg)) {
            VerificationAccumulator acc = new VerificationAccumulator();
            merkleVerifier.verifyLocal(new ParsedProofEvidence(
                    base.manifest(), base.chunkManifest(), badMerkle,
                    new SignedProofBundleModel.BlockchainReceiptEvidence(
                            SignedProofBundleContract.CHAIN_SCHEMA, "chain-1", null, null,
                            base.chainReceipt().batchChainRoot(), "CHAIN_WRITE", validRegistry()),
                    base.policy(), base.fileHashBytes()),
                    VerificationLimits.defaults(), acc, new VerificationSummaryBuilder(), now);
            assertThat(acc.checks()).anyMatch(c -> c.code() == VerificationCode.MERKLE_PROOF_INVALID);
        }

        // Identity mismatch on PublicProofStatus -> STATUS_CONFLICT / failed check
        PublicProofStatus mismatchedIdentity = new PublicProofStatus(
                "rp-proof-" + "0".repeat(64),
                "ACTIVE",
                VerifierTestFixture.FILE_ID,
                "ACTIVE",
                VerifierTestFixture.KEY_ID,
                1,
                null,
                base.manifest().issuedAt(),
                "2026-07-14T12:00:00Z",
                "status-source");
        VerificationContext mismatchCtx = new VerificationContext(
                VerificationLimits.defaults(),
                null,
                id -> Resolution.resolved(mismatchedIdentity),
                null,
                null);
        VerificationAccumulator mismatchChecks = new VerificationAccumulator();
        merkleVerifier.verifyOnlineStatusAndChain(base, mismatchCtx, mismatchChecks,
                new VerificationSummaryBuilder(), now);
        assertThat(mismatchChecks.checks()).anyMatch(c -> c.status() != VerificationCheckStatus.PASS);

        // Missing chunkManifest / merkleProof / chainReceipt / manifest null guards
        ParsedProofEvidence missingAll = new ParsedProofEvidence(null, null, null, null, null, new byte[]{1, 2, 3});
        byte[] copy = missingAll.fileHashBytes();
        copy[0] = 99;
        assertThat(missingAll.fileHashBytes()).containsExactly(1, 2, 3);
        ParsedProofEvidence equalCopy = new ParsedProofEvidence(null, null, null, null, null, new byte[]{1, 2, 3});
        assertThat(missingAll).isEqualTo(equalCopy).hasSameHashCodeAs(equalCopy);

        VerificationAccumulator missingMerkleChecks = new VerificationAccumulator();
        merkleVerifier.verifyLocal(missingAll, VerificationLimits.defaults(),
                missingMerkleChecks, new VerificationSummaryBuilder(), now);
        assertThat(missingMerkleChecks.checks()).anyMatch(c -> c.code() == VerificationCode.MERKLE_PROOF_INVALID);
        assertThat(missingMerkleChecks.checks()).anyMatch(c -> c.code() == VerificationCode.CHAIN_RECEIPT_INVALID);

        // Missing chainReceipt in verifyOnlineStatusAndChain marks live-root indeterminate cleanly
        VerificationContext liveCtx = new VerificationContext(
                VerificationLimits.defaults(), null,
                id -> Resolution.notFound("missing"), query -> Resolution.notFound("missing"), null);
        VerificationAccumulator noReceiptLiveChecks = new VerificationAccumulator();
        merkleVerifier.verifyOnlineStatusAndChain(
                new ParsedProofEvidence(base.manifest(), base.chunkManifest(), base.merkleProof(), null, base.policy(), new byte[0]),
                liveCtx, noReceiptLiveChecks, new VerificationSummaryBuilder(), now);
        assertThat(noReceiptLiveChecks.checks()).anyMatch(c -> c.code() == VerificationCode.LIVE_CHAIN_UNKNOWN);

        // Missing manifest/evidence in Ed25519JwsSignatureVerifier, MerkleAndChainTrustVerifier, and OriginalFileContentVerifier
        assertThat(new Ed25519JwsSignatureVerifier(canonicalJson).verify(
                missingAll, nonCanonicalArchive, VerificationContext.offline(),
                new VerificationAccumulator(), new VerificationSummaryBuilder())).isFalse();
        VerificationAccumulator nullEvidenceContentChecks = new VerificationAccumulator();
        new OriginalFileContentVerifier().verify(tempDir.resolve("missing.txt"), null,
                VerificationLimits.defaults(), nullEvidenceContentChecks, new VerificationSummaryBuilder());
        assertThat(nullEvidenceContentChecks.checks()).anyMatch(c -> c.code() == VerificationCode.CHUNK_MANIFEST_INVALID);

        VerificationAccumulator nullManifestContentChecks = new VerificationAccumulator();
        new OriginalFileContentVerifier().verify(tempDir.resolve("missing.txt"), missingAll,
                VerificationLimits.defaults(), nullManifestContentChecks, new VerificationSummaryBuilder());
        assertThat(nullManifestContentChecks.checks()).anyMatch(c -> c.code() == VerificationCode.CHUNK_MANIFEST_INVALID);

        VerificationAccumulator nullOnlineChecks = new VerificationAccumulator();
        merkleVerifier.verifyOnlineStatusAndChain(null, liveCtx, nullOnlineChecks,
                new VerificationSummaryBuilder(), now);
        assertThat(nullOnlineChecks.checks()).anyMatch(c -> c.code() == VerificationCode.STATUS_UNAVAILABLE);
        assertThat(nullOnlineChecks.checks()).anyMatch(c -> c.code() == VerificationCode.LIVE_CHAIN_UNKNOWN);

        VerificationAccumulator nullManifestOnlineChecks = new VerificationAccumulator();
        merkleVerifier.verifyOnlineStatusAndChain(missingAll, liveCtx, nullManifestOnlineChecks,
                new VerificationSummaryBuilder(), now);
        assertThat(nullManifestOnlineChecks.checks()).anyMatch(c -> c.code() == VerificationCode.STATUS_UNAVAILABLE);
        assertThat(nullManifestOnlineChecks.checks()).anyMatch(c -> c.code() == VerificationCode.LIVE_CHAIN_UNKNOWN);
    }
}
