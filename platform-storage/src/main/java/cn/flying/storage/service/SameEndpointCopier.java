package cn.flying.storage.service;

import cn.flying.storage.config.NodeConfig;
import cn.flying.storage.config.StorageProperties;
import cn.flying.storage.core.S3ClientManager.TopologyLease;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.CopyObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.MetadataDirective;
import software.amazon.awssdk.services.s3.model.S3Exception;

import java.net.URI;
import java.util.Locale;

/**
 * Performs conditional server-side CopyObject transfers when source and target share an S3 endpoint.
 */
@Component
public class SameEndpointCopier {

    private final StorageProperties storageProperties;
    private final DirectUploadOperationIntentStore operationIntentStore;
    private final MeterRegistry meterRegistry;
    private final CrossEndpointStreamer crossEndpointStreamer;

    /** Creates the conditional same-endpoint copy collaborator. */
    public SameEndpointCopier(
            StorageProperties storageProperties,
            DirectUploadOperationIntentStore operationIntentStore,
            MeterRegistry meterRegistry,
            CrossEndpointStreamer crossEndpointStreamer
    ) {
        this.storageProperties = storageProperties;
        this.operationIntentStore = operationIntentStore;
        this.meterRegistry = meterRegistry;
        this.crossEndpointStreamer = crossEndpointStreamer;
    }

    /** Seals public staging to a storage-only object via conditional copy, falling back to bounded streaming. */
    void sealPublicStaging(
            DirectUploadPartDescriptor part,
            S3Client sourceClient,
            HeadObjectResponse stagingHead,
            long deadlineNanos,
            DirectUploadOperationIntentStore.OperationIntent intent
    ) {
        CopyObjectRequest request = CopyObjectRequest.builder()
                .destinationBucket(part.sourceNode())
                .destinationKey(part.stagingDescriptor().sealedObjectName())
                .sourceBucket(part.sourceNode())
                .sourceKey(part.stagingObjectName())
                .copySourceIfMatch(stagingHead.eTag())
                .metadataDirective(MetadataDirective.REPLACE)
                .metadata(DirectUploadTransferSupport.buildMetadata(part))
                .overrideConfiguration(DirectUploadTransferSupport.requestOverrideConfiguration(
                        deadlineNanos,
                        "sealed server-side copy",
                        part.partIndex()))
                .build();
        try {
            operationIntentStore.verify(intent);
            sourceClient.copyObject(request);
            operationIntentStore.verify(intent);
            DirectUploadTransferSupport.incrementTransferMetric(meterRegistry, "sealed_copy", "success");
        } catch (RuntimeException e) {
            if (isPreconditionFailure(e)) {
                DirectUploadTransferSupport.incrementTransferMetric(
                        meterRegistry, "sealed_copy", "precondition_failure");
                throw e;
            }
            DirectUploadTransferSupport.incrementTransferMetric(meterRegistry, "sealed_copy", "fallback");
            crossEndpointStreamer.streamPublicStagingToSealed(
                    part, sourceClient, stagingHead, deadlineNanos, intent);
            DirectUploadTransferSupport.incrementTransferMetric(meterRegistry, "sealed_stream", "success");
        }
    }

    /** Executes conditional server-side copy from the sealed object to a final target bucket/key. */
    void copyWithinEndpoint(
            DirectUploadPartDescriptor part,
            S3Client targetClient,
            HeadObjectResponse sealedHead,
            String targetNode,
            DirectUploadPromotionAttempt attempt
    ) {
        attempt.ensureAuthorized("server-side copy");
        CopyObjectRequest request = CopyObjectRequest.builder()
                .destinationBucket(targetNode)
                .destinationKey(part.finalObjectName())
                .sourceBucket(part.sourceNode())
                .sourceKey(part.stagingDescriptor().sealedObjectName())
                .copySourceIfMatch(sealedHead.eTag())
                .metadataDirective(MetadataDirective.REPLACE)
                .metadata(DirectUploadTransferSupport.buildMetadata(part))
                .overrideConfiguration(DirectUploadTransferSupport.requestOverrideConfiguration(
                        attempt.deadlineNanos(),
                        "server-side copy",
                        part.partIndex()))
                .build();
        attempt.ensureAuthorized("server-side copy");
        targetClient.copyObject(request);
        attempt.ensureAuthorized("server-side copy");
    }

    /** Compares canonical endpoints; identical node names always share an endpoint. */
    boolean hasSameEndpoint(
            String sourceNode,
            String targetNode,
            TopologyLease topology
    ) {
        if (sourceNode.equals(targetNode)) {
            return true;
        }
        NodeConfig source = topology.getNodeConfig(sourceNode);
        NodeConfig target = topology.getNodeConfig(targetNode);
        if (source == null || target == null) {
            return false;
        }
        String sourceEndpoint = canonicalEndpoint(source.getEndpoint());
        String targetEndpoint = canonicalEndpoint(target.getEndpoint());
        return !sourceEndpoint.isEmpty()
                && !targetEndpoint.isEmpty()
                && sourceEndpoint.equals(targetEndpoint);
    }

    /** Returns true when the failure chain indicates a conditional ETag mismatch (412 PreconditionFailed). */
    boolean isPreconditionFailure(Throwable throwable) {
        Throwable current = throwable;
        while (current != null) {
            if (current instanceof S3Exception s3Exception) {
                String code = s3Exception.awsErrorDetails() != null
                        ? s3Exception.awsErrorDetails().errorCode()
                        : "";
                if (s3Exception.statusCode() == 412
                        || "PreconditionFailed".equalsIgnoreCase(code)) {
                    return true;
                }
            }
            current = current.getCause();
        }
        return false;
    }

    /** Normalizes scheme, authority, and path without trailing slashes. */
    private String canonicalEndpoint(String endpoint) {
        if (endpoint == null || endpoint.isBlank()) {
            return "";
        }
        URI uri = URI.create(endpoint.trim()).normalize();
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        String authority = uri.getRawAuthority() == null
                ? ""
                : uri.getRawAuthority().toLowerCase(Locale.ROOT);
        if (scheme.isEmpty() || authority.isEmpty()) {
            return "";
        }
        String path = uri.getRawPath() == null ? "" : uri.getRawPath();
        while (path.endsWith("/") && !path.isEmpty()) {
            path = path.substring(0, path.length() - 1);
        }
        return scheme + "://" + authority + path;
    }
}
