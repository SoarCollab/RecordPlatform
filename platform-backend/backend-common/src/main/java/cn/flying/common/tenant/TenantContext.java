package cn.flying.common.tenant;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.function.Supplier;

/**
 * Multi-tenant execution context powered by JDK 25 {@link ScopedValue} (JEP 506) for structured
 * scoped execution and virtual-thread propagation, with a {@link ThreadLocal} fallback for
 * imperative servlet-filter and test callers.
 *
 * <p>The {@link ScopedValue} carrier is strictly immutable so child threads forked inside
 * structured concurrency scopes never share mutable state. Imperative mutations inside a scope
 * are confined to a thread-local override bound by identity to the active scope frame and vanish
 * automatically on scope exit.
 */
public final class TenantContext {

    private static final Logger log = LoggerFactory.getLogger(TenantContext.class);
    private static final ScopedValue<ScopedTenantState> SCOPED_CONTEXT = ScopedValue.newInstance();
    private static final ThreadLocal<ScopedOverride> SCOPED_OVERRIDE = new ThreadLocal<>();
    private static final ThreadLocal<Long> TENANT_HOLDER = new ThreadLocal<>();
    private static final ThreadLocal<Boolean> IGNORE_ISOLATION = ThreadLocal.withInitial(() -> false);
    private static final long DEFAULT_TENANT_ID = 0L;

    /**
     * Checked-throwing action interface used by {@link #callWithContextChecked(Long, boolean, CheckedAction)}.
     */
    @FunctionalInterface
    public interface CheckedAction<T, E extends Throwable> {
        T execute() throws E;
    }

    /**
     * Immutable state carrier bound inside a JDK 25 {@link ScopedValue} dynamic scope.
     */
    private record ScopedTenantState(Long tenantId, boolean ignoreIsolation) {
    }

    /**
     * Thread-local imperative override scoped by object identity to a single {@link ScopedTenantState} frame.
     */
    private record ScopedOverride(ScopedTenantState ownerScope, Long tenantId, boolean ignoreIsolation) {
    }

    private TenantContext() {}

    /**
     * Sets the active tenant ID in the current scoped frame (or ThreadLocal fallback).
     */
    public static void setTenantId(Long tenantId) {
        if (tenantId == null) {
            return;
        }
        if (SCOPED_CONTEXT.isBound()) {
            ScopedTenantState scope = SCOPED_CONTEXT.get();
            SCOPED_OVERRIDE.set(new ScopedOverride(scope, tenantId, isIgnoreIsolation()));
        } else {
            TENANT_HOLDER.set(tenantId);
        }
    }

    /**
     * Returns the active tenant ID, or {@code null} when none is bound.
     */
    public static Long getTenantId() {
        if (SCOPED_CONTEXT.isBound()) {
            ScopedTenantState scope = SCOPED_CONTEXT.get();
            ScopedOverride override = activeOverride(scope);
            return override != null ? override.tenantId() : scope.tenantId();
        }
        return TENANT_HOLDER.get();
    }

    /**
     * Returns the active tenant ID or falls back to {@code 0L} with a warning log.
     */
    public static Long getTenantIdOrDefault() {
        Long tenantId = getTenantId();
        if (tenantId == null) {
            log.warn("TenantContext not set, using default tenant_id={}. " +
                    "This may indicate missing tenant context in async task, MQ consumer, or test.", DEFAULT_TENANT_ID);
            return DEFAULT_TENANT_ID;
        }
        return tenantId;
    }

    /**
     * Clears tenant ID and isolation state within the active scoped frame, or clears ThreadLocal
     * fallback state when executing outside a {@link ScopedValue} scope.
     */
    public static void clear() {
        if (SCOPED_CONTEXT.isBound()) {
            SCOPED_OVERRIDE.set(new ScopedOverride(SCOPED_CONTEXT.get(), null, false));
        } else {
            SCOPED_OVERRIDE.remove();
            TENANT_HOLDER.remove();
            IGNORE_ISOLATION.remove();
        }
    }

    /**
     * Returns {@code true} when the current thread is executing inside a JEP 506 {@link ScopedValue} binding.
     */
    public static boolean isScopedValueBound() {
        return SCOPED_CONTEXT.isBound();
    }

    // ========== Ignore Isolation Support ==========

    /**
     * Set ignore isolation flag. When true, TenantLineInterceptor will skip tenant filtering.
     */
    public static void setIgnoreIsolation(boolean ignore) {
        if (SCOPED_CONTEXT.isBound()) {
            ScopedTenantState scope = SCOPED_CONTEXT.get();
            SCOPED_OVERRIDE.set(new ScopedOverride(scope, getTenantId(), ignore));
        } else {
            IGNORE_ISOLATION.set(ignore);
        }
    }

    /**
     * Check if tenant isolation should be ignored.
     */
    public static boolean isIgnoreIsolation() {
        if (SCOPED_CONTEXT.isBound()) {
            ScopedTenantState scope = SCOPED_CONTEXT.get();
            ScopedOverride override = activeOverride(scope);
            return override != null ? override.ignoreIsolation() : scope.ignoreIsolation();
        }
        return Boolean.TRUE.equals(IGNORE_ISOLATION.get());
    }

    /**
     * Clear ignore isolation flag.
     */
    public static void clearIgnoreIsolation() {
        if (SCOPED_CONTEXT.isBound()) {
            ScopedTenantState scope = SCOPED_CONTEXT.get();
            SCOPED_OVERRIDE.set(new ScopedOverride(scope, getTenantId(), false));
        } else {
            IGNORE_ISOLATION.remove();
        }
    }

    /**
     * Check if tenant context is set.
     */
    public static boolean isSet() {
        return getTenantId() != null;
    }

    /**
     * Require tenant context to be set, throw exception if not.
     */
    public static Long requireTenantId() {
        Long tenantId = getTenantId();
        if (tenantId == null) {
            throw new IllegalStateException("TenantContext not set - tenant isolation required");
        }
        return tenantId;
    }

    // ========== ScopedValue Structured Execution ==========

    /**
     * Executes an action within an immutable {@link ScopedValue} binding capturing both tenant ID
     * and isolation flag without allocating or retaining {@link ThreadLocal} entries.
     * Any imperative mutations inside the block remain confined to this scope and do not leak out.
     */
    public static void runWithContext(Long tenantId, boolean ignoreIsolation, Runnable action) {
        ScopedOverride previous = SCOPED_OVERRIDE.get();
        try {
            ScopedValue.where(SCOPED_CONTEXT, new ScopedTenantState(tenantId, ignoreIsolation))
                    .run(action);
        } finally {
            restoreOverride(previous);
        }
    }

    /**
     * Executes a supplier within an immutable {@link ScopedValue} binding capturing both tenant ID
     * and isolation flag.
     */
    public static <T> T callWithContext(Long tenantId, boolean ignoreIsolation, Supplier<T> action) {
        ScopedOverride previous = SCOPED_OVERRIDE.get();
        try {
            return ScopedValue.where(SCOPED_CONTEXT, new ScopedTenantState(tenantId, ignoreIsolation))
                    .call(action::get);
        } finally {
            restoreOverride(previous);
        }
    }

    /**
     * Executes a checked-throwing action within an immutable JDK 25 {@link ScopedValue} binding
     * using JEP 506 {@link ScopedValue.CallableOp}.
     */
    public static <T, E extends Throwable> T callWithContextChecked(
            Long tenantId,
            boolean ignoreIsolation,
            CheckedAction<T, E> action) throws E {
        ScopedOverride previous = SCOPED_OVERRIDE.get();
        try {
            ScopedValue.CallableOp<T, E> op = action::execute;
            return ScopedValue.where(SCOPED_CONTEXT, new ScopedTenantState(tenantId, ignoreIsolation))
                    .call(op);
        } finally {
            restoreOverride(previous);
        }
    }

    /**
     * Execute action within specified tenant context (no return value).
     * Automatically restores original context after execution via {@link ScopedValue}.
     */
    public static void runWithTenant(Long tenantId, Runnable action) {
        Long effectiveTenantId = tenantId != null ? tenantId : getTenantId();
        runWithContext(effectiveTenantId, isIgnoreIsolation(), action);
    }

    /**
     * Execute action within specified tenant context (with return value).
     * Automatically restores original context after execution via {@link ScopedValue}.
     */
    public static <T> T callWithTenant(Long tenantId, Supplier<T> action) {
        Long effectiveTenantId = tenantId != null ? tenantId : getTenantId();
        return callWithContext(effectiveTenantId, isIgnoreIsolation(), action);
    }

    /**
     * Executes an action inside the specified tenant while strictly enforcing tenant isolation.
     */
    public static void runWithTenantIsolation(Long tenantId, Runnable action) {
        runWithContext(requireIsolationTenantId(tenantId), false, action);
    }

    /**
     * Executes a supplier inside the specified tenant while strictly enforcing tenant isolation.
     */
    public static <T> T callWithTenantIsolation(Long tenantId, Supplier<T> action) {
        return callWithContext(requireIsolationTenantId(tenantId), false, action);
    }

    private static Long requireIsolationTenantId(Long tenantId) {
        if (tenantId == null) {
            throw new IllegalArgumentException("tenantId must not be null for isolated execution");
        }
        return tenantId;
    }

    // ========== Cross-Tenant Operation Support ==========

    /**
     * Execute action without tenant isolation (cross-tenant query).
     * Restores original isolation state automatically via {@link ScopedValue}; imperative mutations
     * made inside the block stay scoped and do not escape.
     */
    public static <T> T runWithoutIsolation(Supplier<T> action) {
        return callWithContext(getTenantId(), true, action);
    }

    /**
     * Execute action without tenant isolation (cross-tenant query).
     * Restores original isolation state automatically via {@link ScopedValue}.
     */
    public static void runWithoutIsolation(Runnable action) {
        runWithContext(getTenantId(), true, action);
    }

    private static ScopedOverride activeOverride(ScopedTenantState currentScope) {
        ScopedOverride override = SCOPED_OVERRIDE.get();
        return override != null && override.ownerScope() == currentScope ? override : null;
    }

    private static void restoreOverride(ScopedOverride previous) {
        if (previous == null) {
            SCOPED_OVERRIDE.remove();
        } else {
            SCOPED_OVERRIDE.set(previous);
        }
    }
}
