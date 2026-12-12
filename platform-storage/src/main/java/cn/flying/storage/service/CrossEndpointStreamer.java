package cn.flying.storage.service;

import cn.flying.storage.config.StorageProperties;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.ContentStreamProvider;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Bounded cross-endpoint streaming transfer and SHA-256 verification collaborator for direct-upload promotion.
 */
@Component
public class CrossEndpointStreamer {

    static final ScheduledThreadPoolExecutor DEADLINE_ABORT_SCHEDULER =
            createDeadlineAbortScheduler();

    private final StorageProperties storageProperties;
    private final DirectUploadOperationIntentStore operationIntentStore;
    private final MeterRegistry meterRegistry;

    /** Creates the bounded cross-endpoint streamer. */
    public CrossEndpointStreamer(
            StorageProperties storageProperties,
            DirectUploadOperationIntentStore operationIntentStore,
            MeterRegistry meterRegistry
    ) {
        this.storageProperties = storageProperties;
        this.operationIntentStore = operationIntentStore;
        this.meterRegistry = meterRegistry;
    }

    /** Creates a daemon scheduler that removes cancelled deadline-abort tasks on normal stream close. */
    private static ScheduledThreadPoolExecutor createDeadlineAbortScheduler() {
        ScheduledThreadPoolExecutor scheduler = new ScheduledThreadPoolExecutor(1, runnable -> {
            Thread thread = new Thread(runnable, "direct-upload-deadline-abort");
            thread.setDaemon(true);
            return thread;
        });
        scheduler.setRemoveOnCancelPolicy(true);
        scheduler.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        return scheduler;
    }

    /** Streams public staging content to the sealed object key with conditional GET and bounded buffering. */
    void streamPublicStagingToSealed(
            DirectUploadPartDescriptor part,
            S3Client sourceClient,
            HeadObjectResponse stagingHead,
            long deadlineNanos,
            DirectUploadOperationIntentStore.OperationIntent intent
    ) {
        int bufferSize = DirectUploadTransferSupport.effectiveStreamBufferBytes(storageProperties);
        ContentStreamProvider provider = ContentStreamProvider.fromInputStreamSupplier(
                () -> {
                    operationIntentStore.verify(intent);
                    GetObjectRequest sourceRequest = GetObjectRequest.builder()
                            .bucket(part.sourceNode())
                            .key(part.stagingObjectName())
                            .ifMatch(stagingHead.eTag())
                            .overrideConfiguration(DirectUploadTransferSupport.requestOverrideConfiguration(
                                    deadlineNanos,
                                    "public staging GET",
                                    part.partIndex()))
                            .build();
                    ResponseInputStream<GetObjectResponse> stream = sourceClient.getObject(sourceRequest);
                    try {
                        ensureVerificationWithinDeadline(deadlineNanos, part.partIndex());
                        return new DeadlineBoundInputStream(
                                stream,
                                bufferSize,
                                deadlineNanos
                        );
                    } catch (RuntimeException | Error e) {
                        closeRejectedSourceStream(stream, e);
                        throw e;
                    }
                });
        PutObjectRequest request = PutObjectRequest.builder()
                .bucket(part.sourceNode())
                .key(part.stagingDescriptor().sealedObjectName())
                .contentLength(part.size())
                .contentType("application/octet-stream")
                .metadata(DirectUploadTransferSupport.buildMetadata(part))
                .overrideConfiguration(DirectUploadTransferSupport.requestOverrideConfiguration(
                        deadlineNanos,
                        "sealed PUT",
                        part.partIndex()))
                .build();
        operationIntentStore.verify(intent);
        sourceClient.putObject(
                request,
                RequestBody.fromContentProvider(provider, part.size(), "application/octet-stream")
        );
        operationIntentStore.verify(intent);
        ensureVerificationWithinDeadline(deadlineNanos, part.partIndex());
    }

    /** Streams an object with bounded buffering, verifies SHA-256, and returns a candidate aggregate digest. */
    MessageDigest streamAndVerifyObject(
            S3Client client,
            String bucket,
            String objectName,
            HeadObjectResponse objectHead,
            DirectUploadPartDescriptor part,
            DirectUploadDigestAccumulator aggregateDigest,
            long verificationDeadline
    ) {
        MessageDigest candidateAggregateDigest = aggregateDigest.fork();
        streamAndVerifyObjectContent(
                client,
                bucket,
                objectName,
                objectHead,
                part,
                candidateAggregateDigest,
                verificationDeadline
        );
        return candidateAggregateDigest;
    }

    /** Streams a final object to verify size and SHA-256 without mutating the aggregate file digest. */
    void streamAndVerifyObjectContent(
            S3Client client,
            String bucket,
            String objectName,
            HeadObjectResponse objectHead,
            DirectUploadPartDescriptor part,
            long verificationDeadline
    ) {
        streamAndVerifyObjectContent(
                client,
                bucket,
                objectName,
                objectHead,
                part,
                null,
                verificationDeadline
        );
    }

    /** Performs bounded streaming SHA-256 verification and optionally updates a forked aggregate digest. */
    void streamAndVerifyObjectContent(
            S3Client client,
            String bucket,
            String objectName,
            HeadObjectResponse objectHead,
            DirectUploadPartDescriptor part,
            MessageDigest candidateAggregateDigest,
            long verificationDeadline
    ) {
        if (!DirectUploadTransferSupport.CHECKSUM_ALGORITHM_SHA256.equalsIgnoreCase(part.checksumAlgorithm())) {
            throw new IllegalArgumentException("unsupported direct-upload checksum algorithm");
        }
        if (objectHead.contentLength() == null || objectHead.contentLength() != part.size()) {
            throw new IllegalArgumentException("direct-upload object size mismatch");
        }
        if (objectHead.eTag() == null || objectHead.eTag().isBlank()) {
            throw new IllegalArgumentException("direct-upload object ETag is missing");
        }

        MessageDigest chunkDigest = sha256Digest();
        GetObjectRequest request = GetObjectRequest.builder()
                .bucket(bucket)
                .key(objectName)
                .ifMatch(objectHead.eTag())
                .overrideConfiguration(DirectUploadTransferSupport.requestOverrideConfiguration(
                        verificationDeadline,
                        "object GET",
                        part.partIndex()))
                .build();
        int bufferSize = DirectUploadTransferSupport.effectiveStreamBufferBytes(storageProperties);
        ResponseInputStream<GetObjectResponse> responseStream;
        try {
            responseStream = client.getObject(request);
        } catch (SdkClientException e) {
            if (DirectUploadTransferSupport.remainingNanos(verificationDeadline) <= 0) {
                DirectUploadTransferSupport.incrementOperationMetric(meterRegistry, "verification", "timeout");
                throw new IllegalStateException(
                        "direct-upload verification timed out for part " + part.partIndex(), e);
            }
            throw new IllegalStateException("failed to stream direct-upload object", e);
        }
        try (ResponseInputStream<GetObjectResponse> response = responseStream;
             DeadlineBoundInputStream input = new DeadlineBoundInputStream(
                     response,
                     bufferSize,
                     verificationDeadline)) {
            byte[] buffer = new byte[bufferSize];
            long totalRead = 0;
            int read;
            while (true) {
                ensureVerificationWithinDeadline(verificationDeadline, part.partIndex());
                read = input.read(buffer);
                ensureVerificationWithinDeadline(verificationDeadline, part.partIndex());
                if (read == -1) {
                    break;
                }
                totalRead += read;
                if (totalRead > part.size()) {
                    throw new IllegalArgumentException("direct-upload object exceeded declared size");
                }
                chunkDigest.update(buffer, 0, read);
                if (candidateAggregateDigest != null) {
                    candidateAggregateDigest.update(buffer, 0, read);
                }
            }
            if (totalRead != part.size()) {
                throw new IllegalArgumentException("direct-upload object read size mismatch");
            }
        } catch (IOException e) {
            if (DirectUploadTransferSupport.remainingNanos(verificationDeadline) <= 0) {
                DirectUploadTransferSupport.incrementOperationMetric(meterRegistry, "verification", "timeout");
                throw new IllegalStateException(
                        "direct-upload verification timed out for part " + part.partIndex(), e);
            }
            throw new IllegalStateException("failed to stream direct-upload object", e);
        }
        ensureVerificationWithinDeadline(verificationDeadline, part.partIndex());

        String actualCipherHash = DirectUploadTransferSupport.HASH_PREFIX_SHA256
                + HexFormat.of().formatHex(chunkDigest.digest());
        if (!DirectUploadTransferSupport.normalizeHash(actualCipherHash)
                .equals(DirectUploadTransferSupport.normalizeHash(part.cipherHash()))) {
            throw new IllegalArgumentException("direct-upload object checksum mismatch");
        }
    }

    /** Streams a verified sealed object across distinct S3 endpoints without whole-object buffering. */
    void streamAcrossEndpoints(
            DirectUploadPartDescriptor part,
            S3Client sourceClient,
            S3Client targetClient,
            HeadObjectResponse sealedHead,
            String targetNode,
            DirectUploadPromotionAttempt attempt
    ) {
        int bufferSize = DirectUploadTransferSupport.effectiveStreamBufferBytes(storageProperties);
        ContentStreamProvider provider = ContentStreamProvider.fromInputStreamSupplier(
                () -> {
                    attempt.ensureAuthorized("source stream GET");
                    GetObjectRequest sourceRequest = GetObjectRequest.builder()
                            .bucket(part.sourceNode())
                            .key(part.stagingDescriptor().sealedObjectName())
                            .ifMatch(sealedHead.eTag())
                            .overrideConfiguration(DirectUploadTransferSupport.requestOverrideConfiguration(
                                    attempt.deadlineNanos(),
                                    "source stream GET",
                                    part.partIndex()))
                            .build();
                    ResponseInputStream<GetObjectResponse> stream = sourceClient.getObject(sourceRequest);
                    try {
                        attempt.ensureAuthorized("source stream GET");
                        return new DeadlineBoundInputStream(
                                stream,
                                bufferSize,
                                attempt.deadlineNanos()
                        );
                    } catch (RuntimeException | Error e) {
                        closeRejectedSourceStream(stream, e);
                        throw e;
                    }
                });
        RequestBody body = RequestBody.fromContentProvider(
                provider,
                part.size(),
                "application/octet-stream"
        );
        PutObjectRequest request = PutObjectRequest.builder()
                .bucket(targetNode)
                .key(part.finalObjectName())
                .contentLength(part.size())
                .contentType("application/octet-stream")
                .metadata(DirectUploadTransferSupport.buildMetadata(part))
                .overrideConfiguration(DirectUploadTransferSupport.requestOverrideConfiguration(
                        attempt.deadlineNanos(),
                        "target PUT",
                        part.partIndex()))
                .build();
        attempt.ensureAuthorized("target PUT");
        targetClient.putObject(request, body);
        attempt.ensureAuthorized("target PUT");
    }

    /** Checks the monotonic verification deadline and records a timeout metric when exceeded. */
    void ensureVerificationWithinDeadline(long deadlineNanos, int partIndex) {
        if (System.nanoTime() - deadlineNanos >= 0) {
            DirectUploadTransferSupport.incrementOperationMetric(meterRegistry, "verification", "timeout");
            throw new IllegalStateException(
                    "direct-upload verification timed out for part " + partIndex);
        }
    }

    /** Aborts and closes a source stream rejected before handing off to a target PUT body. */
    private void closeRejectedSourceStream(
            ResponseInputStream<GetObjectResponse> stream,
            Throwable failure
    ) {
        try {
            stream.abort();
        } catch (RuntimeException closeFailure) {
            failure.addSuppressed(closeFailure);
        }
        try {
            stream.close();
        } catch (IOException closeFailure) {
            failure.addSuppressed(closeFailure);
        }
    }

    /** Creates a SHA-256 MessageDigest instance. */
    private MessageDigest sha256Digest() {
        try {
            return MessageDigest.getInstance(DirectUploadTransferSupport.CHECKSUM_ALGORITHM_SHA256);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }

    /**
     * Aborts the underlying SDK response if the shared deadline elapses while blocking on body reads.
     */
    private static final class DeadlineBoundInputStream extends BufferedInputStream {
        private final ResponseInputStream<GetObjectResponse> response;
        private final ScheduledFuture<?> abortFuture;

        private DeadlineBoundInputStream(
                ResponseInputStream<GetObjectResponse> response,
                int bufferSize,
                long deadlineNanos
        ) {
            super(response, bufferSize);
            this.response = response;
            this.abortFuture = DEADLINE_ABORT_SCHEDULER.schedule(
                    response::abort,
                    Math.max(0L, deadlineNanos - System.nanoTime()),
                    TimeUnit.NANOSECONDS
            );
        }

        @Override
        public void close() throws IOException {
            try {
                super.close();
            } catch (IOException closeFailure) {
                abortAfterCloseFailure(closeFailure);
                throw closeFailure;
            } catch (RuntimeException | Error closeFailure) {
                abortAfterCloseFailure(closeFailure);
                throw closeFailure;
            }
            abortFuture.cancel(false);
        }

        private void abortAfterCloseFailure(Throwable closeFailure) {
            try {
                response.abort();
                abortFuture.cancel(false);
            } catch (RuntimeException | Error abortFailure) {
                closeFailure.addSuppressed(abortFailure);
            }
        }
    }
}
