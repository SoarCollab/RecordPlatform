package cn.flying.service.sunset;

import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.ObjectProvider;

/**
 * Shared Micrometer telemetry contract for Wave-E3 legacy compatibility paths.
 */
public final class LegacyPathTelemetry {

    public static final String METRIC_NAME = "record_platform_legacy_path_invocations_total";

    public static final String PATH_LEGACY_CHUNK_PROXY_UPLOAD = "legacy_chunk_proxy_upload";
    public static final String PATH_LEGACY_PROOF_BUNDLE_V1_1 = "legacy_proof_bundle_v1_1";
    public static final String PATH_LEGACY_KEY_GRANT_PLAINTEXT_V0 = "legacy_key_grant_plaintext_v0";

    public static final String OUTCOME_ALLOWED = "allowed";
    public static final String OUTCOME_DISABLED = "disabled";

    private LegacyPathTelemetry() {
    }

    /**
     * Resolves an optional {@link MeterRegistry} from a direct test override or Spring provider
     * and increments the canonical legacy invocation counter.
     *
     * @param directRegistry   optional test registry injected directly
     * @param registryProvider optional Spring ObjectProvider for Micrometer registry
     * @param path             canonical legacy path identifier
     * @param operation        operation or endpoint method name
     * @param outcome          normalized invocation outcome ({@code allowed} or {@code disabled})
     */
    public static void record(
            MeterRegistry directRegistry,
            ObjectProvider<MeterRegistry> registryProvider,
            String path,
            String operation,
            String outcome
    ) {
        MeterRegistry registry = directRegistry;
        if (registry == null && registryProvider != null) {
            registry = registryProvider.getIfAvailable();
        }
        record(registry, path, operation, outcome);
    }

    /**
     * Increments the canonical legacy invocation counter when a {@link MeterRegistry} is available.
     *
     * @param registry  nullable Micrometer registry
     * @param path      canonical legacy path identifier
     * @param operation operation or endpoint method name
     * @param outcome   normalized invocation outcome ({@code allowed} or {@code disabled})
     */
    public static void record(
            MeterRegistry registry,
            String path,
            String operation,
            String outcome
    ) {
        if (registry == null) {
            return;
        }
        registry.counter(
                METRIC_NAME,
                "path", path,
                "operation", operation,
                "outcome", outcome
        ).increment();
    }
}
