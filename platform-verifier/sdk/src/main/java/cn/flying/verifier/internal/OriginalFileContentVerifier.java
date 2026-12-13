package cn.flying.verifier.internal;

import cn.flying.verifier.VerificationLimits;
import cn.flying.verifier.contract.SignedProofBundleContract;
import cn.flying.verifier.contract.SignedProofBundleModel;
import cn.flying.verifier.crypto.ProofHashes;
import cn.flying.verifier.model.VerificationCode;

import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.Channels;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import static cn.flying.verifier.internal.ProofValidationSupport.hasBoundedText;
import static cn.flying.verifier.internal.ProofValidationSupport.orEmpty;

/**
 * Validates chunk manifest geometry and streams the original file to verify whole-file and chunk SHA-256 digests.
 */
public final class OriginalFileContentVerifier {

    private static final int STREAM_BUFFER_BYTES = 64 * 1024;

    /**
     * Validates signed chunk evidence and, when valid, hashes the original file; otherwise marks content indeterminate.
     */
    public void verify(
            Path originalFile,
            ParsedProofEvidence evidence,
            VerificationLimits limits,
            VerificationAccumulator checks,
            VerificationSummaryBuilder summary
    ) {
        if (evidence == null) {
            checks.fail(
                    "chunks.contract",
                    "content",
                    VerificationCode.CHUNK_MANIFEST_INVALID,
                    "Chunk evidence schema, hashes, order, count, or total size is invalid");
            checks.indeterminate(
                    "content.original",
                    "content",
                    VerificationCode.CHUNK_MANIFEST_INVALID,
                    "Original-file hashing was skipped because signed chunk evidence is invalid");
            return;
        }
        if (validateChunkManifestShape(evidence, limits, checks)) {
            verifyOriginalFile(originalFile, evidence, limits, checks, summary);
        } else {
            checks.indeterminate(
                    "content.original",
                    "content",
                    VerificationCode.CHUNK_MANIFEST_INVALID,
                    "Original-file hashing was skipped because signed chunk evidence is invalid");
        }
    }

    /** Validates chunk schema, identities, hash fields, order, count, and overflow-safe total size. */
    private boolean validateChunkManifestShape(
            ParsedProofEvidence evidence,
            VerificationLimits limits,
            VerificationAccumulator checks
    ) {
        SignedProofBundleModel.ChunkManifestEvidence chunk = evidence.chunkManifest();
        SignedProofBundleModel.Manifest manifest = evidence.manifest();
        if (chunk == null || manifest == null) {
            checks.fail("chunks.contract", "content", VerificationCode.CHUNK_MANIFEST_INVALID,
                    "Chunk evidence schema, hashes, order, count, or total size is invalid");
            return false;
        }
        boolean valid = SignedProofBundleContract.CHUNK_SCHEMA.equals(chunk.schemaVersion())
                && Objects.equals(manifest.fileId(), chunk.fileId())
                && Objects.equals(manifest.fileVersion(), chunk.fileVersion())
                && ProofHashes.PREFIXED_SHA256.matcher(orEmpty(chunk.contentHash())).matches()
                && ProofHashes.PREFIXED_SHA256.matcher(orEmpty(chunk.manifestHash())).matches()
                && hasBoundedText(chunk.chainRecordId(), 256)
                && SignedProofBundleContract.SOURCE_CHUNK_MANIFEST_SCHEMA.equals(chunk.sourceSchema())
                && ProofHashes.HASH_ALGORITHM.equals(chunk.hashAlgorithm())
                && chunk.chunkSize() > 0
                && chunk.chunkCount() != null
                && chunk.chunkCount() > 0
                && chunk.chunkCount() <= limits.maxChunks()
                && chunk.totalSize() > 0
                && hasBoundedText(chunk.encryptionAlgorithm(), 128)
                && hasBoundedText(chunk.storageBackend(), 128)
                && chunk.chunks() != null
                && chunk.chunks().size() == chunk.chunkCount();
        long total = 0L;
        if (valid) {
            try {
                for (int index = 0; index < chunk.chunks().size(); index++) {
                    SignedProofBundleModel.ChunkEvidence item = chunk.chunks().get(index);
                    valid = item != null
                            && item.index() == index
                            && item.size() > 0
                            && item.size() <= chunk.chunkSize()
                            && (index == chunk.chunks().size() - 1 || item.size() == chunk.chunkSize())
                            && ProofHashes.PREFIXED_SHA256.matcher(orEmpty(item.plainHash())).matches()
                            && ProofHashes.PREFIXED_SHA256.matcher(orEmpty(item.cipherHash())).matches()
                            && hasBoundedText(item.objectPath(), 2048)
                            && ProofHashes.HASH_ALGORITHM.equals(item.checksumAlgorithm());
                    if (!valid) {
                        break;
                    }
                    total = Math.addExact(total, item.size());
                }
            } catch (ArithmeticException e) {
                valid = false;
            }
        }
        valid = valid && total == chunk.totalSize();
        if (valid) {
            checks.pass("chunks.contract", "content", VerificationCode.CHUNK_MANIFEST_VALID,
                    "Chunk evidence is ordered, bounded, and size-consistent",
                    Map.of("chunkCount", String.valueOf(chunk.chunkCount()),
                            "totalSize", String.valueOf(chunk.totalSize())));
        } else {
            checks.fail("chunks.contract", "content", VerificationCode.CHUNK_MANIFEST_INVALID,
                    "Chunk evidence schema, hashes, order, count, or total size is invalid");
        }
        return valid;
    }

    /** Streams the original file once while computing whole-file and per-chunk SHA-256 values. */
    private void verifyOriginalFile(
            Path originalFile,
            ParsedProofEvidence evidence,
            VerificationLimits limits,
            VerificationAccumulator checks,
            VerificationSummaryBuilder summary
    ) {
        if (originalFile == null
                || Files.isSymbolicLink(originalFile)
                || !Files.isRegularFile(originalFile, LinkOption.NOFOLLOW_LINKS)) {
            checks.error("content.input", "content", VerificationCode.VERIFICATION_IO_ERROR,
                    "Original input must be a regular non-symbolic-link file");
            return;
        }
        SignedProofBundleModel.ChunkManifestEvidence chunk = evidence.chunkManifest();
        Set<OpenOption> options = Set.of(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
        try (SeekableByteChannel channel = Files.newByteChannel(originalFile, options);
             InputStream input = Channels.newInputStream(channel)) {
            long fileSize = channel.size();
            if (fileSize > limits.maxOriginalFileBytes()) {
                checks.error("content.limit", "content", VerificationCode.FILE_TOO_LARGE,
                        "Original file exceeds the configured verification byte limit");
                return;
            }
            if (fileSize != chunk.totalSize()) {
                checks.fail("content.size", "content", VerificationCode.FILE_HASH_MISMATCH,
                        "Original file size does not match signed chunk evidence");
                return;
            }
            MessageDigest wholeDigest = ProofHashes.newDigest();
            boolean chunksMatch = true;
            byte[] buffer = new byte[STREAM_BUFFER_BYTES];
            for (SignedProofBundleModel.ChunkEvidence item : chunk.chunks()) {
                MessageDigest chunkDigest = ProofHashes.newDigest();
                long remaining = item.size();
                while (remaining > 0) {
                    int read = input.read(buffer, 0, (int) Math.min(buffer.length, remaining));
                    if (read < 0) {
                        chunksMatch = false;
                        break;
                    }
                    wholeDigest.update(buffer, 0, read);
                    chunkDigest.update(buffer, 0, read);
                    remaining -= read;
                }
                if (remaining != 0
                        || !ProofHashes.equalsSha256(item.plainHash(),
                        ProofHashes.formatDigest(chunkDigest.digest()))) {
                    chunksMatch = false;
                }
            }
            if (input.read() != -1) {
                chunksMatch = false;
            }
            String computed = ProofHashes.formatDigest(wholeDigest.digest());
            summary.computedContentHash = computed;
            String fileHashEntry = parseFileHashEntry(evidence.fileHashBytes());
            boolean fullHashMatches = ProofHashes.equalsSha256(computed, fileHashEntry)
                    && ProofHashes.equalsSha256(computed, chunk.contentHash());
            if (fullHashMatches) {
                checks.pass("content.file-hash", "content", VerificationCode.FILE_HASH_VALID,
                        "Original file SHA-256 matches file.hash and chunk-manifest contentHash");
            } else {
                checks.fail("content.file-hash", "content", VerificationCode.FILE_HASH_MISMATCH,
                        "Original file SHA-256 does not match signed content evidence");
            }
            if (chunksMatch) {
                checks.pass("content.chunk-hashes", "content", VerificationCode.CHUNK_MANIFEST_VALID,
                        "Every original-file chunk SHA-256 matches its signed plainHash");
            } else {
                checks.fail("content.chunk-hashes", "content", VerificationCode.CHUNK_HASH_MISMATCH,
                        "One or more original-file chunks do not match signed plainHash evidence");
            }
        } catch (ProofFormatException e) {
            checks.fail("content.file-hash-entry", "content", e.code(), e.getMessage());
        } catch (IOException e) {
            checks.error("content.io", "content", VerificationCode.VERIFICATION_IO_ERROR,
                    "Original file could not be read completely");
        }
    }

    /** Parses the exact single-line UTF-8 {@code file.hash} contract. */
    private String parseFileHashEntry(byte[] bytes) {
        if (bytes == null || bytes.length != ProofHashes.HASH_PREFIX.length() + 64 + 1
                || bytes[bytes.length - 1] != '\n') {
            throw new ProofFormatException(
                    VerificationCode.CHUNK_MANIFEST_INVALID,
                    "file.hash must contain one prefixed SHA-256 value and one trailing LF");
        }
        for (byte value : bytes) {
            if (value < 0) {
                throw new ProofFormatException(
                        VerificationCode.CHUNK_MANIFEST_INVALID,
                        "file.hash must be ASCII-compatible UTF-8 text");
            }
        }
        String value = new String(bytes, 0, bytes.length - 1, StandardCharsets.UTF_8);
        if (!ProofHashes.PREFIXED_SHA256.matcher(value).matches()) {
            throw new ProofFormatException(
                    VerificationCode.CHUNK_MANIFEST_INVALID,
                    "file.hash contains an invalid SHA-256 value");
        }
        return value;
    }
}
