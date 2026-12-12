package cn.flying.verifier;

import cn.flying.verifier.crypto.CanonicalJson;
import cn.flying.verifier.internal.Ed25519JwsSignatureVerifier;
import cn.flying.verifier.internal.MerkleAndChainTrustVerifier;
import cn.flying.verifier.internal.OriginalFileContentVerifier;
import cn.flying.verifier.internal.ParsedProofArchive;
import cn.flying.verifier.internal.ParsedProofEvidence;
import cn.flying.verifier.internal.ProofArchiveReader;
import cn.flying.verifier.internal.ProofBundleEvidenceValidator;
import cn.flying.verifier.internal.ProofFormatException;
import cn.flying.verifier.internal.VerificationAccumulator;
import cn.flying.verifier.internal.VerificationSummaryBuilder;
import cn.flying.verifier.model.VerificationCode;
import cn.flying.verifier.model.VerificationOutcome;
import cn.flying.verifier.model.VerificationReport;

import java.nio.file.Path;
import java.time.Instant;
import java.util.Objects;

/**
 * Default Spring-free signed proof ZIP v2 verification engine.
 */
public final class DefaultProofVerifier implements ProofVerifier {

    private final ProofArchiveReader archiveReader;
    private final ProofBundleEvidenceValidator evidenceValidator;
    private final OriginalFileContentVerifier contentVerifier;
    private final Ed25519JwsSignatureVerifier signatureVerifier;
    private final MerkleAndChainTrustVerifier merkleAndChainVerifier;

    /** Creates the default strict verifier. */
    public DefaultProofVerifier() {
        this(new CanonicalJson(), new ProofArchiveReader());
    }

    /** Creates a verifier with explicit shared parser components for deterministic tests. */
    DefaultProofVerifier(CanonicalJson canonicalJson, ProofArchiveReader archiveReader) {
        CanonicalJson json = Objects.requireNonNull(canonicalJson);
        this.archiveReader = Objects.requireNonNull(archiveReader);
        this.evidenceValidator = new ProofBundleEvidenceValidator(json);
        this.contentVerifier = new OriginalFileContentVerifier();
        this.signatureVerifier = new Ed25519JwsSignatureVerifier(json);
        this.merkleAndChainVerifier = new MerkleAndChainTrustVerifier();
    }

    /**
     * Verifies archive structure, signed evidence, original bytes, live chain root, and current status.
     */
    @Override
    public VerificationReport verify(Path originalFile, Path proofArchive, VerificationContext suppliedContext) {
        VerificationContext context = suppliedContext == null ? VerificationContext.offline() : suppliedContext;
        VerificationAccumulator checks = new VerificationAccumulator();
        VerificationSummaryBuilder summary = new VerificationSummaryBuilder();
        Instant verifiedAt = Instant.EPOCH;
        try {
            verifiedAt = Objects.requireNonNull(context.clock().instant(), "Verification clock returned null");
            ParsedProofArchive archive = archiveReader.read(proofArchive, context.limits());
            checks.pass("archive.structure", "archive", VerificationCode.ARCHIVE_VALID,
                    "The proof archive satisfies the fixed eight-entry STORED ZIP contract");

            ParsedProofEvidence evidence = evidenceValidator.parseAndValidate(
                    archive, checks, summary, verifiedAt);
            contentVerifier.verify(originalFile, evidence, context.limits(), checks, summary);
            merkleAndChainVerifier.verifyLocal(evidence, context.limits(), checks, summary, verifiedAt);

            if (checks.outcome() != VerificationOutcome.VALID) {
                markTrustChecksSkipped(
                        checks,
                        true,
                        "Trust resolution was skipped because local proof prerequisites failed");
            } else if (signatureVerifier.verify(evidence, archive, context, checks, summary)) {
                merkleAndChainVerifier.verifyOnlineStatusAndChain(
                        evidence, context, checks, summary, verifiedAt);
            } else {
                markTrustChecksSkipped(
                        checks,
                        false,
                        "Online trust resolution was skipped because the proof signature was not trusted");
            }
        } catch (ProofFormatException e) {
            checks.error("input.format", "input", e.code(), e.getMessage());
        } catch (RuntimeException e) {
            checks.error("verifier.internal", "verifier", VerificationCode.INTERNAL_ERROR,
                    "The verifier could not safely complete this proof");
        }
        return new VerificationReport(
                VerificationReport.SCHEMA_VERSION,
                checks.outcome(),
                verifiedAt.toString(),
                VerificationReport.VERIFIER_VERSION,
                summary.build(),
                checks.checks());
    }

    /** Marks trust-dependent dimensions as not executed after a failed prerequisite without making network calls. */
    private void markTrustChecksSkipped(
            VerificationAccumulator checks,
            boolean includeSignature,
            String reason
    ) {
        if (includeSignature) {
            checks.indeterminate(
                    "signature.key",
                    "signature",
                    VerificationCode.SIGNING_KEY_UNAVAILABLE,
                    reason);
        }
        checks.indeterminate(
                "status.current",
                "status",
                VerificationCode.STATUS_UNAVAILABLE,
                reason);
        checks.indeterminate(
                "chain.live-root",
                "chain",
                VerificationCode.LIVE_CHAIN_UNAVAILABLE,
                reason);
    }
}
