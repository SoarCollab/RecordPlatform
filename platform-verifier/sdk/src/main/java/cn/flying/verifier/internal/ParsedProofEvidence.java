package cn.flying.verifier.internal;

import cn.flying.verifier.contract.SignedProofBundleModel;

/**
 * Parsed JSON proof evidence entries paired with defensive access to raw {@code file.hash} bytes.
 */
public record ParsedProofEvidence(
        SignedProofBundleModel.Manifest manifest,
        SignedProofBundleModel.ChunkManifestEvidence chunkManifest,
        SignedProofBundleModel.MerkleProofEvidence merkleProof,
        SignedProofBundleModel.BlockchainReceiptEvidence chainReceipt,
        SignedProofBundleModel.VerificationPolicyEvidence policy,
        byte[] fileHashBytes
) {
    public ParsedProofEvidence {
        fileHashBytes = fileHashBytes == null ? new byte[0] : fileHashBytes.clone();
    }

    /** Returns a defensive copy of the raw {@code file.hash} entry bytes. */
    public byte[] archiveFileHashBytes() {
        return fileHashBytes.clone();
    }
}
