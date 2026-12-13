package cn.flying.verifier.internal;

import cn.flying.verifier.contract.SignedProofBundleModel;

import java.util.Arrays;
import java.util.Objects;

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
    @Override
    public byte[] fileHashBytes() {
        return fileHashBytes.clone();
    }

    /** Returns a defensive copy of the raw {@code file.hash} entry bytes. */
    public byte[] archiveFileHashBytes() {
        return fileHashBytes.clone();
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof ParsedProofEvidence that)) {
            return false;
        }
        return Objects.equals(manifest, that.manifest)
                && Objects.equals(chunkManifest, that.chunkManifest)
                && Objects.equals(merkleProof, that.merkleProof)
                && Objects.equals(chainReceipt, that.chainReceipt)
                && Objects.equals(policy, that.policy)
                && Arrays.equals(fileHashBytes, that.fileHashBytes);
    }

    @Override
    public int hashCode() {
        return 31 * Objects.hash(manifest, chunkManifest, merkleProof, chainReceipt, policy)
                + Arrays.hashCode(fileHashBytes);
    }

    @Override
    public String toString() {
        return "ParsedProofEvidence["
                + "manifest=" + manifest
                + ", chunkManifest=" + chunkManifest
                + ", merkleProof=" + merkleProof
                + ", chainReceipt=" + chainReceipt
                + ", policy=" + policy
                + ", fileHashBytes=" + Arrays.toString(fileHashBytes)
                + ']';
    }
}
