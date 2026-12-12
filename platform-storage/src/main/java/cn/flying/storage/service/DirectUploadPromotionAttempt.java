package cn.flying.storage.service;

import cn.flying.storage.core.S3ClientManager.TopologyLease;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Shared deadline and fencing state for one round of multi-node direct-upload promotion.
 */
final class DirectUploadPromotionAttempt {

    private final long deadlineNanos;
    private final int partIndex;
    private final DirectUploadOperationIntentStore.OperationIntent intent;
    private final DirectUploadOperationIntentStore operationIntentStore;
    private final TopologyLease topology;
    private final AtomicBoolean active = new AtomicBoolean(true);

    DirectUploadPromotionAttempt(
            long deadlineNanos,
            int partIndex,
            DirectUploadOperationIntentStore.OperationIntent intent,
            DirectUploadOperationIntentStore operationIntentStore,
            TopologyLease topology
    ) {
        this.deadlineNanos = deadlineNanos;
        this.partIndex = partIndex;
        this.intent = intent;
        this.operationIntentStore = operationIntentStore;
        this.topology = topology;
    }

    /** Verifies this attempt has not been stopped and remains within its shared deadline. */
    void ensureActive(String operation) {
        if (!active.get() || DirectUploadTransferSupport.remainingNanos(deadlineNanos) <= 0) {
            throw new IllegalStateException(
                    "direct-upload " + operation + " timed out for part " + partIndex);
        }
    }

    /** Verifies deadline, operation intent fencing, and topology lease currency before side effects. */
    void ensureAuthorized(String operation) {
        ensureActive(operation);
        operationIntentStore.verify(intent);
        topology.verifyCurrent();
        ensureActive(operation);
    }

    /** Stops worker tasks once the coordinator times out or is interrupted. */
    void stop() {
        active.set(false);
    }

    long deadlineNanos() {
        return deadlineNanos;
    }

    int partIndex() {
        return partIndex;
    }

    TopologyLease topology() {
        return topology;
    }
}
