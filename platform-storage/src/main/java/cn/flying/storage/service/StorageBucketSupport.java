package cn.flying.storage.service;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.CreateBucketRequest;
import software.amazon.awssdk.services.s3.model.HeadBucketRequest;
import software.amazon.awssdk.services.s3.model.NoSuchBucketException;
import software.amazon.awssdk.services.s3.model.S3Exception;

import java.util.concurrent.TimeUnit;

/**
 * Shared S3 bucket existence check and topology-revision-scoped Caffeine cache helper.
 */
@Component
class StorageBucketSupport {

    private static final Logger log = LoggerFactory.getLogger(StorageBucketSupport.class);
    private static final long DEFAULT_BUCKET_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(15);

    private final Cache<String, Boolean> bucketExistenceCache = Caffeine.newBuilder()
            .expireAfterWrite(30, TimeUnit.MINUTES)
            .maximumSize(256)
            .build();

    /** Ensures the bucket exists on {@code nodeName} using bounded S3 timeouts, scoped by optional {@code topologyRevision}. */
    void ensureBucketExists(
            S3Client client,
            String nodeName,
            String bucketName,
            Long topologyRevision
    ) {
        String cacheKey = buildCacheKey(topologyRevision, nodeName, bucketName);
        if (Boolean.TRUE.equals(bucketExistenceCache.getIfPresent(cacheKey))) {
            return;
        }

        long deadlineNanos = System.nanoTime() + DEFAULT_BUCKET_TIMEOUT_NANOS;
        try {
            client.headBucket(HeadBucketRequest.builder()
                    .bucket(bucketName)
                    .overrideConfiguration(DirectUploadTransferSupport.requestOverrideConfiguration(
                            deadlineNanos, "bucket HEAD", -1))
                    .build());
            bucketExistenceCache.put(cacheKey, true);
        } catch (S3Exception e) {
            if (!isMissingBucket(e)) {
                throw new RuntimeException(
                        "Failed to check/ensure bucket '" + bucketName + "' on node '" + nodeName + "': "
                                + e.getMessage(),
                        e);
            }
            log.warn("Bucket '{}' does not exist on node '{}'; creating", bucketName, nodeName);
            try {
                client.createBucket(CreateBucketRequest.builder()
                        .bucket(bucketName)
                        .overrideConfiguration(DirectUploadTransferSupport.requestOverrideConfiguration(
                                deadlineNanos, "bucket CREATE", -1))
                        .build());
                bucketExistenceCache.put(cacheKey, true);
            } catch (Exception createError) {
                throw new RuntimeException(
                        "Failed to create bucket '" + bucketName + "' on node '" + nodeName + "': "
                                + createError.getMessage(),
                        createError);
            }
        } catch (Exception checkError) {
            throw new RuntimeException(
                    "Failed to check/ensure bucket '" + bucketName + "' on node '" + nodeName + "': "
                            + checkError.getMessage(),
                    checkError);
        }
    }

    /** Ensures the target bucket exists within an active fenced promotion attempt deadline. */
    void ensureBucketExists(
            S3Client client,
            String nodeName,
            DirectUploadPromotionAttempt attempt
    ) {
        attempt.ensureActive("target bucket HEAD");
        String cacheKey = buildCacheKey(attempt.topology().revision(), nodeName, nodeName);
        if (Boolean.TRUE.equals(bucketExistenceCache.getIfPresent(cacheKey))) {
            return;
        }
        try {
            client.headBucket(HeadBucketRequest.builder()
                    .bucket(nodeName)
                    .overrideConfiguration(DirectUploadTransferSupport.requestOverrideConfiguration(
                            attempt.deadlineNanos(), "target bucket HEAD", attempt.partIndex()))
                    .build());
            attempt.ensureActive("target bucket HEAD");
        } catch (S3Exception e) {
            if (isMissingBucket(e)) {
                attempt.ensureAuthorized("target bucket CREATE");
                client.createBucket(CreateBucketRequest.builder()
                        .bucket(nodeName)
                        .overrideConfiguration(DirectUploadTransferSupport.requestOverrideConfiguration(
                                attempt.deadlineNanos(), "target bucket CREATE", attempt.partIndex()))
                        .build());
                attempt.ensureAuthorized("target bucket CREATE");
            } else {
                throw e;
            }
        }
        bucketExistenceCache.put(cacheKey, true);
    }

    private static String buildCacheKey(Long topologyRevision, String nodeName, String bucketName) {
        String topologyNamespace = topologyRevision == null ? "legacy" : "topology-" + topologyRevision;
        return topologyNamespace + ":" + nodeName + ":" + bucketName;
    }

    private static boolean isMissingBucket(S3Exception e) {
        return e instanceof NoSuchBucketException || e.statusCode() == 404;
    }
}
