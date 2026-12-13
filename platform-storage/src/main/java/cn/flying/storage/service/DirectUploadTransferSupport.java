package cn.flying.storage.service;

import cn.flying.storage.config.StorageProperties;
import io.micrometer.core.instrument.MeterRegistry;
import software.amazon.awssdk.awscore.AwsRequestOverrideConfiguration;

import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Shared direct-upload transfer metadata, deadline, and metric helpers used across promotion collaborators.
 */
final class DirectUploadTransferSupport {

    static final String METADATA_FILE_HASH = "file-hash";
    static final String METADATA_TENANT_ID = "tenant-id";
    static final String METADATA_CHECKSUM_ALGORITHM = "checksum-algorithm";
    static final String METADATA_PLAIN_HASH = "plain-hash";
    static final String METADATA_CIPHER_HASH = "cipher-hash";
    static final String CHECKSUM_ALGORITHM_SHA256 = "SHA-256";
    static final String HASH_PREFIX_SHA256 = "sha256:";
    static final int MAX_DIRECT_UPLOAD_ETAG_LENGTH = 255;
    static final String STAGING_PREFIX = "staging/direct-upload";

    private DirectUploadTransferSupport() {
    }

    /** Builds authoritative tenant, plaintext/ciphertext hash, and checksum algorithm S3 metadata. */
    static Map<String, String> buildMetadata(DirectUploadPartDescriptor part) {
        return Map.of(
                METADATA_FILE_HASH, normalizeHash(part.cipherHash()),
                METADATA_TENANT_ID, String.valueOf(part.tenantId()),
                METADATA_CHECKSUM_ALGORITHM, CHECKSUM_ALGORITHM_SHA256,
                METADATA_PLAIN_HASH, normalizeHash(part.plainHash()),
                METADATA_CIPHER_HASH, normalizeHash(part.cipherHash())
        );
    }

    /** Computes remaining monotonic nanoseconds until {@code deadlineNanos}. */
    static long remainingNanos(long deadlineNanos) {
        return deadlineNanos - System.nanoTime();
    }

    /** Binds overall API call and per-attempt timeouts to a single AWS SDK request. */
    static AwsRequestOverrideConfiguration requestOverrideConfiguration(
            long deadlineNanos,
            String operation,
            int partIndex
    ) {
        long remaining = remainingNanos(deadlineNanos);
        if (remaining <= 0) {
            throw new IllegalStateException(
                    "direct-upload " + operation + " timed out for part " + partIndex);
        }
        long attemptNanos = Math.max(
                1L,
                Math.min(TimeUnit.SECONDS.toNanos(60), remaining / 2)
        );
        return AwsRequestOverrideConfiguration.builder()
                .apiCallTimeout(Duration.ofNanos(remaining))
                .apiCallAttemptTimeout(Duration.ofNanos(attemptNanos))
                .build();
    }

    /** Normalizes a prefixed sha256 digest string. */
    static String normalizeHash(String value) {
        return value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
    }

    /** Normalizes a checksum algorithm string. */
    static String normalizeChecksumAlgorithm(String value) {
        return value == null ? "" : value.trim();
    }

    /** Returns effective bounded stream buffer bytes from storage properties. */
    static int effectiveStreamBufferBytes(StorageProperties storageProperties) {
        return storageProperties.getDirectUpload().getEffectiveStreamBufferBytes();
    }

    /** Increments the low-cardinality promotion operation metric. */
    static void incrementOperationMetric(MeterRegistry meterRegistry, String operation, String result) {
        meterRegistry.counter(
                "storage_direct_upload_operations_total",
                "operation",
                operation,
                "result",
                result
        ).increment();
    }

    /** Increments the low-cardinality promotion transfer metric. */
    static void incrementTransferMetric(MeterRegistry meterRegistry, String mode, String result) {
        meterRegistry.counter(
                "storage_direct_upload_transfers_total",
                "mode",
                mode,
                "result",
                result
        ).increment();
    }
}
