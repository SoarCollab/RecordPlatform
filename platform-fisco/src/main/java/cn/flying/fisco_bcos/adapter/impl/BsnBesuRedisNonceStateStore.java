package cn.flying.fisco_bcos.adapter.impl;

import cn.flying.fisco_bcos.config.BsnBesuConfig;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.web3j.crypto.Credentials;

import java.io.IOException;
import java.math.BigInteger;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;

/**
 * Distributed Redis-backed {@link BsnBesuNonceStateStore} using atomic Lua lease ownership
 * and monotonically increasing fencing tokens per {@code (chainId, signer)}.
 *
 * <p>Unlike {@link BsnBesuFileNonceStateStore}, this implementation allows safe Kubernetes
 * rolling updates and automated cold-standby failover across replicas sharing one signer
 * while preserving fail-closed single-active-writer exclusion.
 */
@Slf4j
@RequiredArgsConstructor
public final class BsnBesuRedisNonceStateStore implements BsnBesuNonceStateStore {

    static final String SCHEMA_VERSION = "record-platform-besu-redis-nonce-state.v1";

    private static final Pattern SIGNER_PATTERN = Pattern.compile("^0x[0-9a-f]{40}$");
    private static final String OWNERSHIP_LOST_SENTINEL = "__OWNERSHIP_LOST__";
    private static final long ACQUIRE_RETRY_BACKOFF_MILLIS = 250L;

    /**
     * Atomically acquire an exclusive lease for (chainId, signer) and issue a monotonic fencing token.
     */
    private static final DefaultRedisScript<Long> ACQUIRE_LEASE_SCRIPT = new DefaultRedisScript<>(
            """
            local current = redis.call('GET', KEYS[1])
            if current then
              return -1
            end
            local token = redis.call('INCR', KEYS[2])
            redis.call('SET', KEYS[1], ARGV[1] .. ':' .. tostring(token), 'EX', tonumber(ARGV[2]))
            return token
            """,
            Long.class
    );

    /**
     * Extend the active lease TTL only while the caller still holds the exact lease token.
     */
    private static final DefaultRedisScript<Long> RENEW_LEASE_SCRIPT = new DefaultRedisScript<>(
            """
            if redis.call('GET', KEYS[1]) == ARGV[1] then
              return redis.call('EXPIRE', KEYS[1], tonumber(ARGV[2]))
            end
            return 0
            """,
            Long.class
    );

    /**
     * Atomically validate writer ownership and read the durable state hash fields.
     */
    @SuppressWarnings("rawtypes")
    private static final DefaultRedisScript<List> LOAD_STATE_SCRIPT = new DefaultRedisScript<>(
            """
            if redis.call('GET', KEYS[1]) ~= ARGV[1] then
              return {'__OWNERSHIP_LOST__'}
            end
            if redis.call('EXISTS', KEYS[2]) == 0 then
              return {}
            end
            return redis.call('HMGET', KEYS[2],
              'schema', 'chainId', 'signer', 'nextNonce', 'lastNonce',
              'outcome', 'localTransactionHash', 'remoteTransactionHash',
              'updatedAt', 'fencingToken')
            """,
            List.class
    );

    /**
     * Atomically validate writer lease ownership and monotonic fencing token before persisting state.
     */
    private static final DefaultRedisScript<Long> SAVE_STATE_SCRIPT = new DefaultRedisScript<>(
            """
            if redis.call('GET', KEYS[1]) ~= ARGV[1] then
              return -1
            end
            local existingToken = redis.call('HGET', KEYS[2], 'fencingToken')
            if existingToken and tonumber(existingToken) > tonumber(ARGV[12]) then
              return -2
            end
            redis.call('HSET', KEYS[2],
              'schema', ARGV[3],
              'chainId', ARGV[4],
              'signer', ARGV[5],
              'nextNonce', ARGV[6],
              'lastNonce', ARGV[7],
              'outcome', ARGV[8],
              'localTransactionHash', ARGV[9],
              'remoteTransactionHash', ARGV[10],
              'updatedAt', ARGV[11],
              'fencingToken', ARGV[12])
            redis.call('EXPIRE', KEYS[1], tonumber(ARGV[2]))
            return 1
            """,
            Long.class
    );

    /**
     * Release the writer lease only if still owned by this instance.
     */
    private static final DefaultRedisScript<Long> RELEASE_LEASE_SCRIPT = new DefaultRedisScript<>(
            """
            if redis.call('GET', KEYS[1]) == ARGV[1] then
              return redis.call('DEL', KEYS[1])
            end
            return 0
            """,
            Long.class
    );

    private final BsnBesuConfig besuConfig;
    private final Credentials credentials;
    private final StringRedisTemplate redisTemplate;
    private final ReentrantLock ioLock = new ReentrantLock();
    private final AtomicBoolean ownershipValid = new AtomicBoolean(false);
    private final String ownerId = UUID.randomUUID().toString();

    private String canonicalSigner;
    private String chainId;
    private String leaseKey;
    private String fenceKey;
    private String stateKey;
    private long leaseTtlSeconds;
    private long leaseRenewIntervalSeconds;
    private long fencingToken;
    private String leaseValue;
    private volatile long leaseValidUntilNanos;
    private ScheduledExecutorService renewalScheduler;
    private PersistedState persistedState;

    /**
     * Acquire the distributed lease for {@code (chainId, signer)}, restore the durable state,
     * and start background lease renewal.
     */
    @PostConstruct
    public void initialize() {
        ioLock.lock();
        try {
            if (ownershipValid.get()) {
                throw new IllegalStateException("[BSN Besu] redis nonce state store 已初始化");
            }
            Long configuredChainId = besuConfig.getChainId();
            if (configuredChainId == null || configuredChainId < 0) {
                throw new IllegalStateException("[BSN Besu] chainId 必须配置为非负整数");
            }
            this.chainId = String.valueOf(configuredChainId);
            this.canonicalSigner = canonicalizeSigner(credentials.getAddress());

            BsnBesuConfig.NonceConfig nonceConfig = besuConfig.getNonce();
            if (nonceConfig == null) {
                throw new IllegalStateException("[BSN Besu] nonce config 未配置");
            }
            String keyPrefix = normalizeKeyPrefix(nonceConfig.getKeyPrefix());
            this.leaseTtlSeconds = nonceConfig.getLeaseTtlSeconds();
            this.leaseRenewIntervalSeconds = nonceConfig.getLeaseRenewIntervalSeconds();
            if (leaseTtlSeconds < 3L) {
                throw new IllegalStateException("[BSN Besu] redis nonce leaseTtlSeconds 至少为 3 秒");
            }
            if (leaseRenewIntervalSeconds < 1L || leaseRenewIntervalSeconds >= leaseTtlSeconds) {
                throw new IllegalStateException(
                        "[BSN Besu] redis nonce leaseRenewIntervalSeconds 必须大于 0 且小于 leaseTtlSeconds"
                );
            }
            long leaseAcquireTimeoutSeconds = nonceConfig.getLeaseAcquireTimeoutSeconds();
            if (leaseAcquireTimeoutSeconds < 0L) {
                throw new IllegalStateException("[BSN Besu] redis nonce leaseAcquireTimeoutSeconds 不能为负数");
            }

            // Use Redis Cluster hash-tag {chainId:signer} so multi-key Lua scripts always hit one slot.
            String keyBase = keyPrefix + ":{" + chainId + ":" + canonicalSigner.substring(2) + "}";
            this.leaseKey = keyBase + ":lease";
            this.fenceKey = keyBase + ":fence";
            this.stateKey = keyBase + ":state";

            Long acquiredToken = acquireLeaseWithTimeout(leaseAcquireTimeoutSeconds);
            if (acquiredToken == null || acquiredToken <= 0L) {
                throw new IllegalStateException(
                        "[BSN Besu] 当前 chainId/signer 已被另一个 writer 持有"
                );
            }

            this.fencingToken = acquiredToken;
            this.leaseValue = ownerId + ":" + fencingToken;
            this.leaseValidUntilNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(leaseTtlSeconds);
            this.ownershipValid.set(true);

            this.persistedState = readPersistedState();
            startRenewalScheduler();
            log.info(
                    "[BSN Besu nonce] 已获取 Redis signer writer 租约, chainId={}, signer={}, fencingToken={}",
                    chainId,
                    canonicalSigner,
                    fencingToken
            );
        } catch (IOException exception) {
            releaseOwnershipResources();
            throw new IllegalStateException("[BSN Besu] 无法初始化 Redis nonce 持久状态", exception);
        } catch (RuntimeException exception) {
            releaseOwnershipResources();
            throw exception;
        } finally {
            ioLock.unlock();
        }
    }

    /**
     * Load the persisted nonce high watermark while verifying active lease ownership.
     */
    @Override
    public PersistedState load(String requestedSigner) throws IOException {
        ioLock.lock();
        try {
            requireOwnedSigner(requestedSigner);
            requireValidOwnership();
            this.persistedState = readPersistedState();
            return persistedState;
        } catch (DataAccessException exception) {
            throw new IOException("Failed to load BSN Besu nonce state from Redis", exception);
        } finally {
            ioLock.unlock();
        }
    }

    /**
     * Atomically save the latest nonce state in Redis gated by lease ownership and fencing token.
     */
    @Override
    public void save(String requestedSigner, PersistedState state) throws IOException {
        ioLock.lock();
        try {
            requireOwnedSigner(requestedSigner);
            requireValidOwnership();
            if (state == null) {
                throw new IllegalArgumentException("Nonce persisted state is required");
            }
            Long result = redisTemplate.execute(
                    SAVE_STATE_SCRIPT,
                    List.of(leaseKey, stateKey),
                    leaseValue,
                    String.valueOf(leaseTtlSeconds),
                    SCHEMA_VERSION,
                    chainId,
                    canonicalSigner,
                    state.nextNonce().toString(),
                    nullableValue(state.lastNonce()),
                    state.outcome().name(),
                    nullableValue(state.localTransactionHash()),
                    nullableValue(state.remoteTransactionHash()),
                    Instant.now().toString(),
                    String.valueOf(fencingToken)
            );
            if (Long.valueOf(-2L).equals(result)) {
                ownershipValid.set(false);
                throw new IOException("BSN Besu signer fencing token is stale");
            }
            if (!Long.valueOf(1L).equals(result)) {
                ownershipValid.set(false);
                throw new IOException("BSN Besu signer ownership lease is not held");
            }
            this.leaseValidUntilNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(leaseTtlSeconds);
            this.persistedState = state;
        } catch (DataAccessException exception) {
            throw new IOException("Failed to save BSN Besu nonce state to Redis", exception);
        } finally {
            ioLock.unlock();
        }
    }

    /**
     * Stop renewal and release the Redis writer lease while preserving durable state and fence counters.
     */
    @PreDestroy
    public void close() {
        ioLock.lock();
        try {
            releaseOwnershipResources();
        } finally {
            ioLock.unlock();
        }
    }

    /** Return the current instance's fencing token for testing and diagnostics. */
    long getFencingToken() {
        return fencingToken;
    }

    /**
     * Try to acquire the exclusive Redis writer lease, optionally waiting for bounded rolling-update handoff.
     */
    private Long acquireLeaseWithTimeout(long leaseAcquireTimeoutSeconds) {
        long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(leaseAcquireTimeoutSeconds);
        while (true) {
            Long token = redisTemplate.execute(
                    ACQUIRE_LEASE_SCRIPT,
                    List.of(leaseKey, fenceKey),
                    ownerId,
                    String.valueOf(leaseTtlSeconds)
            );
            if (token != null && token > 0L) {
                return token;
            }
            if (System.nanoTime() >= deadlineNanos) {
                return token;
            }
            try {
                Thread.sleep(ACQUIRE_RETRY_BACKOFF_MILLIS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("[BSN Besu] 获取 Redis nonce writer 租约时被中断", interrupted);
            }
        }
    }

    /** Return whether this store believes its writer lease is still active. */
    boolean isOwnershipValid() {
        return ownershipValid.get() && System.nanoTime() <= leaseValidUntilNanos;
    }

    /**
     * Stop background lease renewal without releasing the Redis lease key so tests can simulate
     * a stalled writer experiencing natural TTL expiry.
     */
    void pauseRenewalForTesting() {
        ScheduledExecutorService scheduler = renewalScheduler;
        renewalScheduler = null;
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
    }

    /**
     * Renew the writer lease on schedule; mark ownership invalid immediately on lease loss.
     */
    void renewLeaseTick() {
        if (!ownershipValid.get()) {
            return;
        }
        try {
            Long renewed = redisTemplate.execute(
                    RENEW_LEASE_SCRIPT,
                    List.of(leaseKey),
                    leaseValue,
                    String.valueOf(leaseTtlSeconds)
            );
            if (Long.valueOf(1L).equals(renewed)) {
                leaseValidUntilNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(leaseTtlSeconds);
            } else {
                ownershipValid.set(false);
                log.error("[BSN Besu nonce] Redis writer 租约已丢失, chainId={}, signer={}, token={}",
                        chainId, canonicalSigner, fencingToken);
            }
        } catch (RuntimeException exception) {
            if (System.nanoTime() > leaseValidUntilNanos) {
                ownershipValid.set(false);
            }
            log.warn("[BSN Besu nonce] 续期 Redis writer 租约失败, token={}: {}",
                    fencingToken, exception.getMessage());
        }
    }

    /** Start daemon lease renewal scheduler. */
    private void startRenewalScheduler() {
        renewalScheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "bsn-besu-redis-nonce-lease");
            thread.setDaemon(true);
            return thread;
        });
        renewalScheduler.scheduleWithFixedDelay(
                this::renewLeaseTick,
                leaseRenewIntervalSeconds,
                leaseRenewIntervalSeconds,
                TimeUnit.SECONDS
        );
    }

    /** Read and strictly validate the persisted Redis hash state under lease ownership. */
    private PersistedState readPersistedState() throws IOException {
        List<?> raw = redisTemplate.execute(
                LOAD_STATE_SCRIPT,
                List.of(leaseKey, stateKey),
                leaseValue
        );
        if (raw == null || raw.isEmpty()) {
            return null;
        }
        if (OWNERSHIP_LOST_SENTINEL.equals(raw.get(0))) {
            ownershipValid.set(false);
            throw new IOException("BSN Besu signer ownership lease is not held");
        }
        if (raw.size() != 10) {
            throw new IllegalStateException("[BSN Besu] redis nonce state 字段数量不完整");
        }

        String schema = requireField(raw.get(0), "schema");
        if (!SCHEMA_VERSION.equals(schema)) {
            throw new IllegalStateException("[BSN Besu] redis nonce state schema 不匹配");
        }
        String storedChainId = requireField(raw.get(1), "chainId");
        if (!chainId.equals(storedChainId)) {
            throw new IllegalStateException("[BSN Besu] redis nonce state chainId 不匹配");
        }
        String storedSigner = requireField(raw.get(2), "signer");
        if (!canonicalSigner.equals(storedSigner)) {
            throw new IllegalStateException("[BSN Besu] redis nonce state signer 不匹配");
        }

        BigInteger nextNonce = parseNonce(requireField(raw.get(3), "nextNonce"), "nextNonce");
        BigInteger lastNonce = parseOptionalNonce(stringOrEmpty(raw.get(4)), "lastNonce");
        Outcome outcome = parseOutcome(requireField(raw.get(5), "outcome"));
        String localTxHash = optionalValue(stringOrEmpty(raw.get(6)));
        String remoteTxHash = optionalValue(stringOrEmpty(raw.get(7)));
        parseUpdatedAt(requireField(raw.get(8), "updatedAt"));
        long storedToken = parseFencingToken(requireField(raw.get(9), "fencingToken"));
        if (storedToken > fencingToken) {
            ownershipValid.set(false);
            throw new IOException("BSN Besu signer fencing token is stale");
        }

        try {
            return new PersistedState(nextNonce, lastNonce, outcome, localTxHash, remoteTxHash);
        } catch (IllegalArgumentException exception) {
            throw new IllegalStateException("[BSN Besu] redis nonce state 语义不一致", exception);
        }
    }

    /** Stop renewal and release Redis lease key best-effort without deleting state or fence counter. */
    private void releaseOwnershipResources() {
        ScheduledExecutorService scheduler = renewalScheduler;
        renewalScheduler = null;
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
        boolean hadLease = ownershipValid.getAndSet(false);
        if (hadLease && leaseKey != null && leaseValue != null) {
            try {
                redisTemplate.execute(RELEASE_LEASE_SCRIPT, List.of(leaseKey), leaseValue);
            } catch (RuntimeException exception) {
                log.warn("[BSN Besu nonce] 释放 Redis writer 租约失败, key={}", leaseKey, exception);
            }
        }
        leaseValidUntilNanos = 0L;
    }

    private void requireOwnedSigner(String requestedSigner) {
        if (!canonicalSigner.equals(canonicalizeSigner(requestedSigner))) {
            throw new IllegalArgumentException("Nonce state store does not own the requested signer");
        }
    }

    private void requireValidOwnership() throws IOException {
        if (!isOwnershipValid()) {
            ownershipValid.set(false);
            throw new IOException("BSN Besu signer ownership lease is not held");
        }
    }

    private static String normalizeKeyPrefix(String keyPrefix) {
        if (keyPrefix == null || keyPrefix.isBlank()) {
            throw new IllegalStateException("[BSN Besu] redis nonce keyPrefix 未配置");
        }
        String trimmed = keyPrefix.trim();
        while (trimmed.endsWith(":")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        if (trimmed.isEmpty()) {
            throw new IllegalStateException("[BSN Besu] redis nonce keyPrefix 不能为空");
        }
        return trimmed;
    }

    private static String canonicalizeSigner(String signer) {
        if (signer == null) {
            throw new IllegalArgumentException("BSN Besu signer address is required");
        }
        String normalized = signer.trim().toLowerCase(Locale.ROOT);
        if (!normalized.startsWith("0x")) {
            normalized = "0x" + normalized;
        }
        if (!SIGNER_PATTERN.matcher(normalized).matches()) {
            throw new IllegalArgumentException("BSN Besu signer address is invalid");
        }
        return normalized;
    }

    private static String requireField(Object value, String field) {
        String text = value == null ? null : Objects.toString(value, null);
        if (text == null) {
            throw new IllegalStateException("[BSN Besu] redis nonce state 缺少字段 " + field);
        }
        return text;
    }

    private static String stringOrEmpty(Object value) {
        return value == null ? "" : value.toString();
    }

    private static String optionalValue(String value) {
        return value.isEmpty() ? null : value;
    }

    private static String nullableValue(Object value) {
        return value == null ? "" : value.toString();
    }

    private static BigInteger parseNonce(String value, String field) {
        try {
            BigInteger nonce = new BigInteger(value);
            if (nonce.signum() < 0) {
                throw new NumberFormatException("negative nonce");
            }
            return nonce;
        } catch (NumberFormatException exception) {
            throw new IllegalStateException("[BSN Besu] redis nonce state " + field + " 格式错误", exception);
        }
    }

    private static BigInteger parseOptionalNonce(String value, String field) {
        return value.isEmpty() ? null : parseNonce(value, field);
    }

    private static Outcome parseOutcome(String value) {
        try {
            return Outcome.valueOf(value);
        } catch (IllegalArgumentException exception) {
            throw new IllegalStateException("[BSN Besu] redis nonce state outcome 格式错误", exception);
        }
    }

    private static void parseUpdatedAt(String value) {
        try {
            Instant.parse(value);
        } catch (DateTimeParseException exception) {
            throw new IllegalStateException("[BSN Besu] redis nonce state updatedAt 格式错误", exception);
        }
    }

    private static long parseFencingToken(String value) {
        try {
            long token = Long.parseLong(value);
            if (token <= 0L) {
                throw new NumberFormatException("non-positive fencing token");
            }
            return token;
        } catch (NumberFormatException exception) {
            throw new IllegalStateException("[BSN Besu] redis nonce state fencingToken 格式错误", exception);
        }
    }
}
