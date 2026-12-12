package cn.flying.verifier.internal;

import cn.flying.verifier.contract.SignedProofBundleContract;
import cn.flying.verifier.contract.SignedProofBundleModel;
import cn.flying.verifier.crypto.CanonicalJson;
import cn.flying.verifier.crypto.ProofHashes;
import cn.flying.verifier.model.VerificationCode;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

import static cn.flying.verifier.internal.ProofValidationSupport.effectiveAtValid;
import static cn.flying.verifier.internal.ProofValidationSupport.matches;
import static cn.flying.verifier.internal.ProofValidationSupport.orEmpty;

/**
 * Parses and validates signed JSON evidence entries, manifest metadata, entry digests, policy, and README.
 */
public final class ProofBundleEvidenceValidator {

    private static final Pattern PROOF_ID = Pattern.compile("^rp-proof-[0-9a-f]{64}$");
    private static final Pattern EXTERNAL_ID = Pattern.compile("^[A-Za-z0-9_-]{1,192}$");
    private static final Pattern KEY_ID = Pattern.compile("^[A-Za-z0-9._-]{1,64}$");
    private static final Pattern BATCH_NO = Pattern.compile("^[A-Za-z0-9._:-]{1,128}$");
    private static final Set<String> ISSUED_STATUSES = Set.of("ACTIVE", "SUPERSEDED");

    private final CanonicalJson canonicalJson;

    /** Creates an evidence validator backed by the shared canonical JSON codec. */
    public ProofBundleEvidenceValidator(CanonicalJson canonicalJson) {
        this.canonicalJson = Objects.requireNonNull(canonicalJson);
    }

    /**
     * Strictly parses all JSON entries, populates summary fields, and validates manifest, digests, policy, and README.
     */
    public ParsedProofEvidence parseAndValidate(
            ParsedProofArchive archive,
            VerificationAccumulator checks,
            VerificationSummaryBuilder summary,
            Instant verifiedAt
    ) {
        ParsedProofEvidence evidence = parseEvidence(archive, checks);
        populateSummary(evidence, summary);
        validateManifest(evidence.manifest(), checks, verifiedAt);
        validateEvidenceDigests(archive, evidence.manifest(), checks);
        validatePolicyAndReadme(evidence, archive, checks);
        return evidence;
    }

    /** Strictly parses all JSON entries and records canonical byte mismatches. */
    private ParsedProofEvidence parseEvidence(ParsedProofArchive archive, VerificationAccumulator checks) {
        SignedProofBundleModel.Manifest manifest = parseCanonical(
                archive, SignedProofBundleContract.MANIFEST_ENTRY,
                SignedProofBundleModel.Manifest.class, checks);
        SignedProofBundleModel.ChunkManifestEvidence chunkManifest = parseCanonical(
                archive, SignedProofBundleContract.CHUNK_MANIFEST_ENTRY,
                SignedProofBundleModel.ChunkManifestEvidence.class, checks);
        SignedProofBundleModel.MerkleProofEvidence merkleProof = parseCanonical(
                archive, SignedProofBundleContract.MERKLE_PROOF_ENTRY,
                SignedProofBundleModel.MerkleProofEvidence.class, checks);
        SignedProofBundleModel.BlockchainReceiptEvidence chainReceipt = parseCanonical(
                archive, SignedProofBundleContract.BLOCKCHAIN_RECEIPT_ENTRY,
                SignedProofBundleModel.BlockchainReceiptEvidence.class, checks);
        SignedProofBundleModel.VerificationPolicyEvidence policy = parseCanonical(
                archive, SignedProofBundleContract.VERIFICATION_POLICY_ENTRY,
                SignedProofBundleModel.VerificationPolicyEvidence.class, checks);
        return new ParsedProofEvidence(
                manifest,
                chunkManifest,
                merkleProof,
                chainReceipt,
                policy,
                archive.required(SignedProofBundleContract.FILE_HASH_ENTRY));
    }

    /** Parses one strict JSON entry and compares it with its canonical reserialization. */
    private <T> T parseCanonical(
            ParsedProofArchive archive,
            String entryName,
            Class<T> type,
            VerificationAccumulator checks
    ) {
        byte[] bytes = archive.required(entryName);
        try {
            T parsed = canonicalJson.read(bytes, type);
            if (parsed == null) {
                throw new IllegalArgumentException("Proof JSON document must contain an object");
            }
            if (canonicalJson.isCanonical(bytes, parsed)) {
                checks.pass("json." + entryName, "json", VerificationCode.ARCHIVE_VALID,
                        entryName + " is strict canonical JSON");
            } else {
                checks.fail("json." + entryName, "json", VerificationCode.JSON_NON_CANONICAL,
                        entryName + " is not in the signed canonical JSON form");
            }
            return parsed;
        } catch (IllegalArgumentException e) {
            throw new ProofFormatException(
                    VerificationCode.JSON_INVALID,
                    entryName + " is not valid bounded strict JSON",
                    e);
        }
    }

    /** Copies safe manifest and evidence identifiers into the report summary. */
    private void populateSummary(ParsedProofEvidence evidence, VerificationSummaryBuilder summary) {
        SignedProofBundleModel.Manifest manifest = evidence.manifest();
        summary.proofId = manifest.proofId();
        summary.manifestSchema = manifest.schemaVersion();
        summary.fileId = manifest.fileId();
        summary.fileVersion = manifest.fileVersion();
        summary.leafId = manifest.leafId();
        summary.batchNo = manifest.batchNo();
        summary.issuedAt = manifest.issuedAt();
        summary.issuedStatus = manifest.issuedStatus();
        if (manifest.signature() != null) {
            summary.keyId = manifest.signature().keyId();
            summary.keyVersion = manifest.signature().keyVersion();
            summary.keyFingerprint = manifest.signature().publicKeyFingerprint();
        }
        summary.contentHash = evidence.chunkManifest().contentHash();
        summary.merkleRoot = evidence.merkleProof().merkleRoot();
        SignedProofBundleModel.ContractRegistryEvidence registry = evidence.chainReceipt().contractRegistry();
        if (registry != null) {
            summary.chainType = registry.chainType();
            summary.chainId = registry.chainId();
            summary.groupId = registry.groupId();
            summary.contractAddress = registry.contractAddress();
            summary.contractVersion = registry.semanticVersion();
            summary.abiFingerprint = registry.abiFingerprint();
        }
        summary.batchTransactionHash = evidence.chainReceipt().batchTransactionHash();
    }

    /** Validates top-level identifiers, lifecycle fields, locations, and issuance time. */
    private void validateManifest(
            SignedProofBundleModel.Manifest manifest,
            VerificationAccumulator checks,
            Instant now
    ) {
        boolean valid = manifest != null
                && SignedProofBundleContract.MANIFEST_SCHEMA.equals(manifest.schemaVersion())
                && matches(PROOF_ID, manifest.proofId())
                && matches(EXTERNAL_ID, manifest.fileId())
                && manifest.fileVersion() != null
                && manifest.fileVersion() > 0
                && matches(EXTERNAL_ID, manifest.leafId())
                && matches(BATCH_NO, manifest.batchNo())
                && ISSUED_STATUSES.contains(manifest.issuedStatus())
                && validateIssuedAt(manifest.issuedAt(), now)
                && expectedStatusLocation(manifest).equals(manifest.statusLocation())
                && validateManifestSignatureMetadata(manifest);
        if (valid) {
            checks.pass("manifest.contract", "manifest", VerificationCode.ARCHIVE_VALID,
                    "Manifest schema, identifiers, issuance time, status, and resolver locations are valid");
        } else {
            checks.fail("manifest.contract", "manifest", VerificationCode.MANIFEST_INVALID,
                    "Manifest schema, identifiers, issuance time, status, or resolver locations are invalid");
        }
    }

    /** Validates signing metadata and the exact relative key discovery path. */
    private boolean validateManifestSignatureMetadata(SignedProofBundleModel.Manifest manifest) {
        SignedProofBundleModel.SignatureMetadata signature = manifest.signature();
        if (signature == null
                || !"EdDSA".equals(signature.algorithm())
                || !matches(KEY_ID, signature.keyId())
                || signature.keyVersion() == null
                || signature.keyVersion() <= 0
                || !ProofHashes.PREFIXED_SHA256.matcher(orEmpty(signature.publicKeyFingerprint())).matches()) {
            return false;
        }
        String expected = "/api/v1/public/proof-keys/" + signature.keyId()
                + "/versions/" + signature.keyVersion();
        return expected.equals(signature.verificationKeyLocation());
    }

    /** Validates the six exact manifest evidence digest entries against archive bytes. */
    private void validateEvidenceDigests(
            ParsedProofArchive archive,
            SignedProofBundleModel.Manifest manifest,
            VerificationAccumulator checks
    ) {
        List<SignedProofBundleModel.EntryDigest> digests = manifest.entries();
        boolean valid = digests != null && digests.size() == SignedProofBundleContract.EVIDENCE_ENTRY_ORDER.size();
        if (valid) {
            for (int index = 0; index < digests.size(); index++) {
                SignedProofBundleModel.EntryDigest digest = digests.get(index);
                String expectedName = SignedProofBundleContract.EVIDENCE_ENTRY_ORDER.get(index);
                byte[] bytes = archive.required(expectedName);
                valid = digest != null
                        && expectedName.equals(digest.name())
                        && Objects.equals(
                                SignedProofBundleContract.mediaTypeForEvidenceEntry(expectedName),
                                digest.mediaType())
                        && ProofHashes.PREFIXED_SHA256.matcher(orEmpty(digest.sha256())).matches()
                        && digest.required()
                        && digest.present()
                        && digest.size() == bytes.length
                        && ProofHashes.equalsSha256(digest.sha256(), ProofHashes.sha256(bytes));
                if (!valid) {
                    break;
                }
            }
        }
        if (valid) {
            checks.pass("manifest.entry-digests", "manifest", VerificationCode.ARCHIVE_VALID,
                    "Every signed evidence length and SHA-256 matches the exact archive bytes");
        } else {
            checks.fail("manifest.entry-digests", "manifest",
                    VerificationCode.ARCHIVE_ENTRY_DIGEST_MISMATCH,
                    "One or more signed evidence lengths or SHA-256 digests do not match");
        }
    }

    /** Requires the one supported signed policy and exact explanatory README. */
    private void validatePolicyAndReadme(
            ParsedProofEvidence evidence,
            ParsedProofArchive archive,
            VerificationAccumulator checks
    ) {
        boolean policyValid = SignedProofBundleContract.expectedVerificationPolicy().equals(evidence.policy());
        if (policyValid) {
            checks.pass("policy.contract", "policy", VerificationCode.ARCHIVE_VALID,
                    "The signed verification policy is the supported v2 policy");
        } else {
            checks.fail("policy.contract", "policy", VerificationCode.UNSUPPORTED_POLICY,
                    "The signed verification policy is unknown or has drifted");
        }
        byte[] expectedReadme = SignedProofBundleContract.README.getBytes(StandardCharsets.UTF_8);
        if (MessageDigest.isEqual(expectedReadme, archive.required(SignedProofBundleContract.README_ENTRY))) {
            checks.pass("policy.readme", "policy", VerificationCode.ARCHIVE_VALID,
                    "README.verify.md matches the supported signed verification instructions");
        } else {
            checks.fail("policy.readme", "policy", VerificationCode.UNSUPPORTED_POLICY,
                    "README.verify.md does not match the supported signed instructions");
        }
    }

    /** Returns the expected fixed proof-status path. */
    private String expectedStatusLocation(SignedProofBundleModel.Manifest manifest) {
        return "/api/v1/public/proofs/" + orEmpty(manifest.proofId()) + "/status";
    }

    /** Parses issuance time and rejects values later than verification time. */
    private boolean validateIssuedAt(String value, Instant now) {
        return effectiveAtValid(value, now);
    }
}
