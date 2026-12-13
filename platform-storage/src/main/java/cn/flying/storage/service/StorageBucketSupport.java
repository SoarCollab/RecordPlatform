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

    private final Cache<String, Boolean> bucketExistenceCache = Caffeine.newBuilder()
            .expireAfterWrite(30, TimeUnit.MINUTES)
            .maximumSize(256)
            .build();

    /** Ensures the bucket exists on {@code nodeName}, scoped by optional {@code topologyRevision}. */
    void ensureBucketExists(
            S3Client client,
            String nodeName,
            String bucketName,
            Long topologyRevision
    ) {
        String topologyNamespace = topologyRevision == null
                ? "legacy"
                : "topology-" + topologyRevision;
        String cacheKey = topologyNamespace + ":" + nodeName + ":" + bucketName;
        if (Boolean.TRUE.equals(bucketExistenceCache.getIfPresent(cacheKey))) {
            return;
        }

        try {
            client.headBucket(HeadBucketRequest.builder().bucket(bucketName).build());
            bucketExistenceCache.put(cacheKey, true);
        } catch (S3Exception e) {
            if (!(e instanceof NoSuchBucketException) && e.statusCode() != 404) {
                throw new RuntimeException(
                        "Failed to check/ensure bucket '" + bucketName + "' on node '" + nodeName + "': "
                                + e.getMessage(),
                        e);
            }
            log.warn("Bucket '{}' does not exist on node '{}'; creating", bucketName, nodeName);
            try {
                client.createBucket(CreateBucketRequest.builder().bucket(bucketName).build());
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
}
