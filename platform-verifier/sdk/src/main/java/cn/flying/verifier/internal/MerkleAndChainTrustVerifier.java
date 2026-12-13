package cn.flying.verifier.internal;

import cn.flying.verifier.VerificationContext;
import cn.flying.verifier.VerificationLimits;
import cn.flying.verifier.contract.SignedProofBundleContract;
import cn.flying.verifier.contract.SignedProofBundleModel;
import cn.flying.verifier.crypto.ContractRegistryFingerprint;
import cn.flying.verifier.crypto.MerkleProofs;
import cn.flying.verifier.crypto.ProofHashes;
import cn.flying.verifier.model.ChainQuery;
import cn.flying.verifier.model.ChainRootEvidence;
import cn.flying.verifier.model.PublicProofStatus;
import cn.flying.verifier.model.VerificationCode;
import cn.flying.verifier.resolver.Resolution;
import cn.flying.verifier.resolver.ResolutionState;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

import static cn.flying.verifier.internal.ProofValidationSupport.TRANSACTION_HASH;
import static cn.flying.verifier.internal.ProofValidationSupport.effectiveAtValid;
import static cn.flying.verifier.internal.ProofValidationSupport.hasBoundedText;
import static cn.flying.verifier.internal.ProofValidationSupport.matches;
import static cn.flying.verifier.internal.ProofValidationSupport.orEmpty;
import static cn.flying.verifier.internal.ProofValidationSupport.safeResolutionMessage;
import static cn.flying.verifier.internal.ProofValidationSupport.sameInstant;

/**
 * Verifies local Merkle proofs, signed chain receipt/registry snapshots, and post-signature online status/chain roots.
 */
public final class MerkleAndChainTrustVerifier {

    private static final Pattern SEMANTIC_VERSION = Pattern.compile(
            "^[0-9]+\\.[0-9]+\\.[0-9]+(?:-[0-9A-Za-z.-]+)?$");
    private static final Pattern ADDRESS = Pattern.compile("^0x[0-9a-f]{40}$");
    private static final Set<String> ALLOWED_CHAIN_TYPES = Set.of("LOCAL_FISCO", "BSN_FISCO", "BSN_BESU");
    private static final Set<String> FISCO_CHAIN_TYPES = Set.of("LOCAL_FISCO", "BSN_FISCO");
    private static final Set<String> REGISTRY_STATUSES = Set.of("ACTIVE", "DEPRECATED");

    /** Verifies local Merkle path and signed chain receipt / immutable contract registry evidence. */
    public void verifyLocal(
            ParsedProofEvidence evidence,
            VerificationLimits limits,
            VerificationAccumulator checks,
            VerificationSummaryBuilder summary,
            Instant verifiedAt
    ) {
        verifyMerkle(evidence, limits, checks, summary);
        validateChainReceipt(evidence, checks, summary, verifiedAt);
    }

    /** Resolves current online proof lifecycle status and live blockchain root after signature trust passes. */
    public void verifyOnlineStatusAndChain(
            ParsedProofEvidence evidence,
            VerificationContext context,
            VerificationAccumulator checks,
            VerificationSummaryBuilder summary,
            Instant verifiedAt
    ) {
        if (evidence == null) {
            checks.indeterminate("status.current", "status", VerificationCode.STATUS_UNAVAILABLE,
                    "Current proof status is unavailable without signed proof evidence");
            checks.indeterminate("chain.live-root", "chain", VerificationCode.LIVE_CHAIN_UNKNOWN,
                    "Live chain verification requires signed proof evidence");
            return;
        }
        if (evidence.manifest() == null) {
            checks.indeterminate("status.current", "status", VerificationCode.STATUS_UNAVAILABLE,
                    "Current proof status is unavailable without signed manifest evidence");
        } else {
            resolveCurrentStatus(evidence.manifest(), context, checks, summary, verifiedAt);
        }
        resolveLiveChain(evidence, context, checks, summary);
    }

    /** Validates the Merkle evidence hash, leaf, ordered path, and declared root. */
    private void verifyMerkle(
            ParsedProofEvidence evidence,
            VerificationLimits limits,
            VerificationAccumulator checks,
            VerificationSummaryBuilder summary
    ) {
        SignedProofBundleModel.MerkleProofEvidence merkle = evidence.merkleProof();
        SignedProofBundleModel.ChunkManifestEvidence chunkManifest = evidence.chunkManifest();
        boolean valid = merkle != null
                && chunkManifest != null
                && SignedProofBundleContract.MERKLE_SCHEMA.equals(merkle.schemaVersion())
                && "MANIFEST_HASH".equals(merkle.evidenceType())
                && ProofHashes.PREFIXED_SHA256.matcher(orEmpty(merkle.evidenceHash())).matches()
                && ProofHashes.PREFIXED_SHA256.matcher(
                orEmpty(chunkManifest.manifestHash())).matches()
                && ProofHashes.equalsSha256(merkle.evidenceHash(), chunkManifest.manifestHash())
                && MerkleProofs.PROOF_ALGORITHM.equals(merkle.proofAlgorithm())
                && ProofHashes.RAW_SHA256.matcher(orEmpty(merkle.leafHash())).matches()
                && ProofHashes.RAW_SHA256.matcher(orEmpty(merkle.merkleRoot())).matches()
                && merkle.leafIndex() != null
                && merkle.leafIndex() >= 0
                && merkle.proofPath() != null
                && merkle.proofPath().size() <= limits.maxProofNodes()
                && proofPathMatchesLeafIndex(merkle.leafIndex(), merkle.proofPath());
        String computedRoot = null;
        if (valid) {
            String computedLeaf = MerkleProofs.calculateLeafHash(merkle.evidenceHash());
            computedRoot = MerkleProofs.calculateRootFromProof(computedLeaf, merkle.proofPath());
            valid = computedLeaf.equals(merkle.leafHash())
                    && computedRoot != null
                    && computedRoot.equals(merkle.merkleRoot());
        }
        summary.computedMerkleRoot = computedRoot;
        if (valid) {
            checks.pass("merkle.path", "merkle", VerificationCode.MERKLE_PROOF_VALID,
                    "Merkle leaf and ordered proof path reproduce the signed root");
        } else {
            checks.fail("merkle.path", "merkle", VerificationCode.MERKLE_PROOF_INVALID,
                    "Merkle evidence, leaf, proof path, or root is invalid");
        }
    }

    /** Validates signed receipt source semantics and immutable registry identity/fingerprint. */
    private void validateChainReceipt(
            ParsedProofEvidence evidence,
            VerificationAccumulator checks,
            VerificationSummaryBuilder summary,
            Instant now
    ) {
        SignedProofBundleModel.BlockchainReceiptEvidence receipt = evidence.chainReceipt();
        if (receipt == null) {
            checks.fail("chain.receipt", "chain", VerificationCode.CHAIN_RECEIPT_INVALID,
                    "Signed batch receipt source, transaction, chain record, or root is invalid");
            checks.fail("chain.registry", "chain", VerificationCode.CONTRACT_REGISTRY_INVALID,
                    "Immutable Sharing contract registry snapshot or fingerprint is invalid");
            return;
        }
        SignedProofBundleModel.ChunkManifestEvidence chunkManifest = evidence.chunkManifest();
        SignedProofBundleModel.MerkleProofEvidence merkleProof = evidence.merkleProof();
        boolean receiptValid = SignedProofBundleContract.CHAIN_SCHEMA.equals(receipt.schemaVersion())
                && hasBoundedText(receipt.chainRecordId(), 256)
                && chunkManifest != null
                && Objects.equals(receipt.chainRecordId(), chunkManifest.chainRecordId())
                && ProofHashes.RAW_SHA256.matcher(orEmpty(receipt.batchChainRoot())).matches()
                && merkleProof != null
                && receipt.batchChainRoot().equals(merkleProof.merkleRoot())
                && validOptionalTransactionHash(receipt.fileTransactionHash())
                && validConfirmationMatrix(receipt);
        if (receiptValid) {
            checks.pass("chain.receipt", "chain", VerificationCode.CHAIN_RECEIPT_VALID,
                    "Signed batch receipt source, transaction, chain record, and root are consistent");
        } else {
            checks.fail("chain.receipt", "chain", VerificationCode.CHAIN_RECEIPT_INVALID,
                    "Signed batch receipt source, transaction, chain record, or root is invalid");
        }

        boolean registryValid = validateRegistry(receipt.contractRegistry(), now);
        if (registryValid) {
            checks.pass("chain.registry", "chain", VerificationCode.CONTRACT_REGISTRY_VALID,
                    "Immutable Sharing contract registry snapshot and fingerprint are valid");
        } else {
            checks.fail("chain.registry", "chain", VerificationCode.CONTRACT_REGISTRY_INVALID,
                    "Immutable Sharing contract registry snapshot or fingerprint is invalid");
        }
        if (receipt.contractRegistry() != null) {
            summary.contractVersion = receipt.contractRegistry().semanticVersion();
        }
    }

    /** Resolves and classifies the current proof lifecycle state without caching it locally. */
    private void resolveCurrentStatus(
            SignedProofBundleModel.Manifest manifest,
            VerificationContext context,
            VerificationAccumulator checks,
            VerificationSummaryBuilder summary,
            Instant verifiedAt
    ) {
        Resolution<PublicProofStatus> resolution;
        try {
            resolution = context.proofStatusResolver().resolve(manifest.proofId());
        } catch (RuntimeException e) {
            resolution = Resolution.error("Proof status resolver failed");
        }
        if (resolution == null || resolution.state() != ResolutionState.RESOLVED || resolution.value() == null) {
            VerificationCode code = resolution != null && resolution.state() == ResolutionState.NOT_FOUND
                    ? VerificationCode.STATUS_UNKNOWN
                    : VerificationCode.STATUS_UNAVAILABLE;
            checks.indeterminate("status.current", "status", code,
                    safeResolutionMessage(resolution, "Current proof status is unavailable"));
            return;
        }
        PublicProofStatus status = resolution.value();
        boolean identityValid = Objects.equals(manifest.proofId(), status.proofId())
                && Objects.equals(manifest.issuedStatus(), status.issuedStatus())
                && manifest.signature() != null
                && Objects.equals(manifest.signature().keyId(), status.keyId())
                && Objects.equals(manifest.signature().keyVersion(), status.keyVersion())
                && sameInstant(manifest.issuedAt(), status.issuedAt())
                && positiveStatusVersion(status.statusVersion())
                && statusTimeOrderValid(status.issuedAt(), status.updatedAt(), verifiedAt);
        if (!identityValid) {
            checks.fail("status.current", "status", VerificationCode.STATUS_INVALID,
                    "Current status response does not match the signed proof identity");
            return;
        }
        summary.currentStatus = status.status();
        switch (orEmpty(status.status())) {
            case "ACTIVE" -> checks.pass("status.current", "status", VerificationCode.STATUS_ACTIVE,
                    "Current proof status is ACTIVE");
            case "REVOKED" -> checks.fail("status.current", "status", VerificationCode.STATUS_REVOKED,
                    "Current proof status is REVOKED");
            case "SUPERSEDED" -> checks.fail("status.current", "status", VerificationCode.STATUS_SUPERSEDED,
                    "Current proof status is SUPERSEDED");
            case "INVALID" -> checks.fail("status.current", "status", VerificationCode.STATUS_INVALID,
                    "Current proof status is INVALID");
            default -> checks.fail("status.current", "status", VerificationCode.STATUS_UNKNOWN,
                    "Current proof status value is unsupported");
        }
    }

    /** Resolves a live chain root and compares every configured chain identity dimension. */
    private void resolveLiveChain(
            ParsedProofEvidence evidence,
            VerificationContext context,
            VerificationAccumulator checks,
            VerificationSummaryBuilder summary
    ) {
        SignedProofBundleModel.BlockchainReceiptEvidence chainReceipt = evidence.chainReceipt();
        SignedProofBundleModel.Manifest manifest = evidence.manifest();
        if (chainReceipt == null || manifest == null) {
            checks.indeterminate("chain.live-root", "chain", VerificationCode.LIVE_CHAIN_UNKNOWN,
                    "Live chain root cannot be queried without chain receipt and manifest evidence");
            return;
        }
        SignedProofBundleModel.ContractRegistryEvidence registry = chainReceipt.contractRegistry();
        if (registry == null) {
            checks.indeterminate("chain.live-root", "chain", VerificationCode.LIVE_CHAIN_UNKNOWN,
                    "Live chain root cannot be queried without registry evidence");
            return;
        }
        ChainQuery query = new ChainQuery(
                registry.chainType(),
                registry.chainId(),
                registry.groupId(),
                registry.contractAddress(),
                evidence.manifest().batchNo(),
                evidence.chainReceipt().batchTransactionHash(),
                evidence.chainReceipt().batchChainRoot());
        Resolution<ChainRootEvidence> resolution;
        try {
            resolution = context.chainRootResolver().resolve(query);
        } catch (RuntimeException e) {
            resolution = Resolution.error("Live chain resolver failed");
        }
        if (resolution == null || resolution.state() != ResolutionState.RESOLVED || resolution.value() == null) {
            VerificationCode code = resolution != null && resolution.state() == ResolutionState.NOT_FOUND
                    ? VerificationCode.LIVE_CHAIN_UNKNOWN
                    : VerificationCode.LIVE_CHAIN_UNAVAILABLE;
            checks.indeterminate("chain.live-root", "chain", code,
                    safeResolutionMessage(resolution, "Live chain root is unavailable"));
            return;
        }
        ChainRootEvidence live = resolution.value();
        boolean identityMatches = ChainRootEvidence.SCHEMA_VERSION.equals(live.schemaVersion())
                && Objects.equals(query.chainType(), live.chainType())
                && Objects.equals(query.chainId(), live.chainId())
                && Objects.equals(query.groupId(), live.groupId())
                && Objects.equals(query.contractAddress(), live.contractAddress())
                && Objects.equals(query.batchNo(), live.batchNo())
                && Objects.equals(query.expectedMerkleRoot(), live.merkleRoot())
                && sameTransactionHash(query.expectedTransactionHash(), live.transactionHash())
                && live.blockNumber() != null
                && live.blockNumber() >= 0;
        if (identityMatches) {
            summary.liveBlockNumber = live.blockNumber();
            summary.liveChainSource = live.source();
            checks.pass("chain.live-root", "chain", VerificationCode.LIVE_CHAIN_MATCH,
                    "Live chain gateway returned the signed batch root and identity",
                    Map.of("source", orEmpty(live.source()),
                            "blockNumber", String.valueOf(live.blockNumber())));
        } else {
            checks.fail("chain.live-root", "chain", VerificationCode.LIVE_CHAIN_MISMATCH,
                    "Live chain root, transaction, block, or registry identity does not match signed evidence");
        }
    }

    /** Validates one immutable contract registry snapshot including recomputed fingerprint. */
    private boolean validateRegistry(SignedProofBundleModel.ContractRegistryEvidence registry, Instant now) {
        if (registry == null
                || !"record-platform-contract-registry-entry.v1".equals(registry.schemaVersion())
                || !"Sharing".equals(registry.contractName())
                || !hasBoundedText(registry.semanticVersion(), 64)
                || !matches(SEMANTIC_VERSION, registry.semanticVersion())
                || !ALLOWED_CHAIN_TYPES.contains(registry.chainType())
                || !hasBoundedText(registry.chainId(), 128)
                || !matches(ADDRESS, registry.contractAddress())
                || !"ABI-CANONICAL-JSON-SHA256-V1".equals(registry.abiFingerprintAlgorithm())
                || !ProofHashes.PREFIXED_SHA256.matcher(orEmpty(registry.abiFingerprint())).matches()
                || !ProofHashes.PREFIXED_SHA256.matcher(orEmpty(registry.artifactBytecodeSha256())).matches()
                || !ProofHashes.PREFIXED_SHA256.matcher(orEmpty(registry.onChainCodeSha256())).matches()
                || !ProofHashes.PREFIXED_SHA256.matcher(orEmpty(registry.registryFingerprint())).matches()
                || !REGISTRY_STATUSES.contains(registry.status())
                || !"REDEPLOY_ADDRESS".equals(registry.upgradeStrategy())
                || !effectiveAtValid(registry.effectiveAt(), now)) {
            return false;
        }
        boolean fisco = FISCO_CHAIN_TYPES.contains(registry.chainType());
        if ((fisco && !hasBoundedText(registry.groupId(), 128))
                || (!fisco && registry.groupId() != null)) {
            return false;
        }
        boolean hasDeploymentTx = registry.deploymentTransactionHash() != null;
        boolean hasDeploymentBlock = registry.deploymentBlockNumber() != null;
        if (hasDeploymentTx != hasDeploymentBlock
                || (hasDeploymentTx && !TRANSACTION_HASH.matcher(registry.deploymentTransactionHash()).matches())
                || (hasDeploymentBlock && registry.deploymentBlockNumber() < 0)) {
            return false;
        }
        return ProofHashes.equalsSha256(
                registry.registryFingerprint(),
                ContractRegistryFingerprint.calculate(registry));
    }

    /** Enforces the write/query confirmation-source transaction matrix. */
    private boolean validConfirmationMatrix(SignedProofBundleModel.BlockchainReceiptEvidence receipt) {
        return switch (orEmpty(receipt.confirmationSource())) {
            case "CHAIN_WRITE" -> receipt.batchTransactionHash() != null
                    && TRANSACTION_HASH.matcher(receipt.batchTransactionHash()).matches();
            case "CHAIN_QUERY_BEFORE_WRITE", "CHAIN_QUERY_AFTER_WRITE" -> receipt.batchTransactionHash() == null;
            default -> false;
        };
    }

    /** Validates an optional transaction hash. */
    private boolean validOptionalTransactionHash(String value) {
        return value == null || TRANSACTION_HASH.matcher(value).matches();
    }

    /** Requires a positive signed-64-bit monotonic lifecycle version. */
    private boolean positiveStatusVersion(String value) {
        if (value == null || !value.matches("^[1-9][0-9]{0,18}$")) {
            return false;
        }
        try {
            return Long.parseLong(value) > 0;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    /** Requires each Merkle sibling direction to agree with the declared zero-based leaf index. */
    private boolean proofPathMatchesLeafIndex(
            int leafIndex,
            List<SignedProofBundleModel.ProofNode> proofPath
    ) {
        int currentIndex = leafIndex;
        for (SignedProofBundleModel.ProofNode node : proofPath) {
            if (node == null
                    || !ProofHashes.RAW_SHA256.matcher(orEmpty(node.hash())).matches()) {
                return false;
            }
            String expectedPosition = (currentIndex & 1) == 0 ? MerkleProofs.RIGHT : MerkleProofs.LEFT;
            if (!expectedPosition.equals(node.position())) {
                return false;
            }
            currentIndex >>>= 1;
        }
        return currentIndex == 0;
    }

    /** Compares optional transaction hashes after removing the allowed prefix and hexadecimal case. */
    private boolean sameTransactionHash(String left, String right) {
        if (left == null || right == null) {
            return left == null && right == null;
        }
        if (!TRANSACTION_HASH.matcher(left).matches() || !TRANSACTION_HASH.matcher(right).matches()) {
            return false;
        }
        String normalizedLeft = left.startsWith("0x") ? left.substring(2) : left;
        String normalizedRight = right.startsWith("0x") ? right.substring(2) : right;
        return MessageDigest.isEqual(
                normalizedLeft.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.US_ASCII),
                normalizedRight.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.US_ASCII));
    }

    /** Requires an update timestamp between issuance and the current verification instant. */
    private boolean statusTimeOrderValid(String issuedAt, String updatedAt, Instant now) {
        if (!hasBoundedText(issuedAt, 128) || !hasBoundedText(updatedAt, 128) || now == null) {
            return false;
        }
        try {
            Instant issued = OffsetDateTime.parse(issuedAt).toInstant();
            Instant updated = OffsetDateTime.parse(updatedAt).toInstant();
            return !updated.isBefore(issued) && !updated.isAfter(now);
        } catch (DateTimeParseException e) {
            return false;
        }
    }
}
