package cn.flying.fisco_bcos.adapter.impl;

import cn.flying.fisco_bcos.config.BsnBesuConfig;
import cn.flying.fisco_bcos.config.BsnBesuNonceStoreConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.web3j.crypto.Credentials;
import org.web3j.crypto.Hash;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Unit tests for {@link BsnBesuRedisNonceStateStore} and {@link BsnBesuNonceStoreConfiguration}.
 */
class BsnBesuRedisNonceStateStoreTest {

    private static final long CHAIN_ID = 1337L;
    private static final Credentials CREDENTIALS = Credentials.create("1".repeat(64));
    private static final Credentials OTHER_CREDENTIALS = Credentials.create("2".repeat(64));

    @Test
    @SuppressWarnings("unchecked")
    void shouldAcquireLoadSaveRenewAndReleaseLease() throws Exception {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        String txHash = Hash.sha3("0xdeadbeef");
        String updatedAt = Instant.now().toString();

        List<String> persistedRow = List.of(
                BsnBesuRedisNonceStateStore.SCHEMA_VERSION,
                String.valueOf(CHAIN_ID),
                CREDENTIALS.getAddress().toLowerCase(),
                "12",
                "11",
                BsnBesuNonceStateStore.Outcome.ACCEPTED.name(),
                txHash,
                txHash,
                updatedAt,
                "3"
        );
        when(redisTemplate.execute(any(RedisScript.class), anyList(), any(Object[].class)))
                .thenReturn(4L)
                .thenReturn(persistedRow)
                .thenReturn(persistedRow)
                .thenReturn(1L)
                .thenReturn(1L)
                .thenReturn(1L);

        BsnBesuRedisNonceStateStore store = new BsnBesuRedisNonceStateStore(
                newConfig(CHAIN_ID),
                CREDENTIALS,
                redisTemplate
        );
        store.initialize();

        try {
            assertThat(store.getFencingToken()).isEqualTo(4L);
            assertThat(store.isOwnershipValid()).isTrue();

            BsnBesuNonceStateStore.PersistedState loaded = store.load(CREDENTIALS.getAddress());
            assertThat(loaded).isNotNull();
            assertThat(loaded.nextNonce()).isEqualTo(BigInteger.valueOf(12));
            assertThat(loaded.outcome()).isEqualTo(BsnBesuNonceStateStore.Outcome.ACCEPTED);

            store.save(
                    CREDENTIALS.getAddress(),
                    new BsnBesuNonceStateStore.PersistedState(
                            BigInteger.valueOf(13),
                            BigInteger.valueOf(12),
                            BsnBesuNonceStateStore.Outcome.BROADCASTING,
                            txHash,
                            null
                    )
            );
            store.renewLeaseTick();
            assertThat(store.isOwnershipValid()).isTrue();
        } finally {
            store.close();
        }
        assertThat(store.isOwnershipValid()).isFalse();
    }

    @Test
    @SuppressWarnings("unchecked")
    void shouldFailClosedWhenWriterLeaseIsHeldOrLost() throws Exception {
        StringRedisTemplate conflictRedis = mock(StringRedisTemplate.class);
        when(conflictRedis.execute(any(RedisScript.class), anyList(), any(Object[].class)))
                .thenReturn(-1L);

        BsnBesuRedisNonceStateStore conflictingStore = new BsnBesuRedisNonceStateStore(
                newConfig(CHAIN_ID),
                CREDENTIALS,
                conflictRedis
        );
        assertThatThrownBy(conflictingStore::initialize)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("另一个 writer");

        StringRedisTemplate staleRedis = mock(StringRedisTemplate.class);
        when(staleRedis.execute(any(RedisScript.class), anyList(), any(Object[].class)))
                .thenReturn(2L)
                .thenReturn(List.of())
                .thenReturn(-2L);

        BsnBesuRedisNonceStateStore staleStore = new BsnBesuRedisNonceStateStore(
                newConfig(CHAIN_ID),
                CREDENTIALS,
                staleRedis
        );
        staleStore.initialize();
        try {
            assertThatThrownBy(() -> staleStore.save(
                    CREDENTIALS.getAddress(),
                    new BsnBesuNonceStateStore.PersistedState(
                            BigInteger.ONE,
                            BigInteger.ZERO,
                            BsnBesuNonceStateStore.Outcome.BROADCASTING,
                            Hash.sha3("0x01"),
                            null
                    )
            ))
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining("fencing token is stale");
            assertThat(staleStore.isOwnershipValid()).isFalse();
        } finally {
            staleStore.close();
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void shouldRejectInvalidConfigForeignSignerAndRenewLoss() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);

        BsnBesuConfig invalidLease = newConfig(CHAIN_ID);
        invalidLease.getNonce().setLeaseTtlSeconds(2L);
        BsnBesuRedisNonceStateStore invalidStore =
                new BsnBesuRedisNonceStateStore(invalidLease, CREDENTIALS, redisTemplate);
        assertThatThrownBy(invalidStore::initialize)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("leaseTtlSeconds");

        BsnBesuConfig invalidRenew = newConfig(CHAIN_ID);
        invalidRenew.getNonce().setLeaseRenewIntervalSeconds(30L);
        BsnBesuRedisNonceStateStore invalidRenewStore =
                new BsnBesuRedisNonceStateStore(invalidRenew, CREDENTIALS, redisTemplate);
        assertThatThrownBy(invalidRenewStore::initialize)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("leaseRenewIntervalSeconds");

        when(redisTemplate.execute(any(RedisScript.class), anyList(), any(Object[].class)))
                .thenReturn(1L)
                .thenReturn(List.of())
                .thenReturn(0L);
        BsnBesuRedisNonceStateStore activeStore =
                new BsnBesuRedisNonceStateStore(newConfig(CHAIN_ID), CREDENTIALS, redisTemplate);
        activeStore.initialize();
        try {
            assertThatThrownBy(() -> activeStore.load(OTHER_CREDENTIALS.getAddress()))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("does not own");

            activeStore.renewLeaseTick();
            assertThat(activeStore.isOwnershipValid()).isFalse();
            assertThatThrownBy(() -> activeStore.load(CREDENTIALS.getAddress()))
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining("lease is not held");
        } finally {
            activeStore.close();
        }
    }

    @Test
    void configurationShouldInstantiateBothFileAndRedisStores(@TempDir Path tempDir) {
        BsnBesuNonceStoreConfiguration config = new BsnBesuNonceStoreConfiguration();
        BsnBesuConfig besuConfig = newConfig(CHAIN_ID);
        besuConfig.getNonce().setStateDirectory(tempDir.toString());

        BsnBesuNonceStateStore fileStore = config.fileNonceStateStore(besuConfig, CREDENTIALS);
        BsnBesuNonceStateStore redisStore = config.redisNonceStateStore(
                besuConfig, CREDENTIALS, mock(StringRedisTemplate.class));

        assertThat(fileStore).isInstanceOf(BsnBesuFileNonceStateStore.class);
        assertThat(redisStore).isInstanceOf(BsnBesuRedisNonceStateStore.class);
    }

    @Test
    @SuppressWarnings("unchecked")
    void shouldUseClusterHashTagsRetryAcquireAndWrapRedisErrorsAsIoException() throws Exception {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        BsnBesuConfig config = newConfig(CHAIN_ID);
        config.getNonce().setLeaseAcquireTimeoutSeconds(2L);

        ArgumentCaptor<List<String>> keysCaptor = ArgumentCaptor.forClass(List.class);
        when(redisTemplate.execute(any(RedisScript.class), keysCaptor.capture(), any(Object[].class)))
                .thenReturn(-1L)
                .thenReturn(9L)
                .thenReturn(List.of())
                .thenThrow(new QueryTimeoutException("redis timeout"))
                .thenThrow(new QueryTimeoutException("redis timeout"))
                .thenReturn(1L);

        BsnBesuRedisNonceStateStore store = new BsnBesuRedisNonceStateStore(config, CREDENTIALS, redisTemplate);
        store.initialize();
        try {
            assertThat(store.getFencingToken()).isEqualTo(9L);
            String expectedHashTag = "{" + CHAIN_ID + ":" + CREDENTIALS.getAddress().substring(2).toLowerCase() + "}";
            assertThat(keysCaptor.getAllValues().get(0))
                    .allSatisfy(key -> assertThat(key).contains(expectedHashTag));

            assertThatThrownBy(() -> store.load(CREDENTIALS.getAddress()))
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining("Failed to load");

            assertThatThrownBy(() -> store.save(
                    CREDENTIALS.getAddress(),
                    new BsnBesuNonceStateStore.PersistedState(
                            BigInteger.ONE,
                            BigInteger.ZERO,
                            BsnBesuNonceStateStore.Outcome.BROADCASTING,
                            Hash.sha3("0x01"),
                            null
                    )
            ))
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining("Failed to save");
        } finally {
            store.close();
        }
    }

    @Test
    void shouldRejectUnsupportedNonceStoreTypesEarly() {
        assertThatCode(() -> BsnBesuNonceStoreConfiguration.validateStoreType(null)).doesNotThrowAnyException();
        assertThatCode(() -> BsnBesuNonceStoreConfiguration.validateStoreType("  ")).doesNotThrowAnyException();
        assertThatCode(() -> BsnBesuNonceStoreConfiguration.validateStoreType("file")).doesNotThrowAnyException();
        assertThatCode(() -> BsnBesuNonceStoreConfiguration.validateStoreType("redis")).doesNotThrowAnyException();
        assertThatThrownBy(() -> BsnBesuNonceStoreConfiguration.validateStoreType("Redis"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("expected 'file' or 'redis'");
        BsnBesuConfig invalidConfig = newConfig(CHAIN_ID);
        invalidConfig.getNonce().setStoreType("invalid");
        assertThatThrownBy(() -> new BsnBesuNonceStoreConfiguration().nonceStoreTypeValidator(invalidConfig).afterPropertiesSet())
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static BsnBesuConfig newConfig(long chainId) {
        BsnBesuConfig config = new BsnBesuConfig();
        config.setChainId(chainId);
        config.getNonce().setStoreType("redis");
        config.getNonce().setKeyPrefix("fisco:bsn-besu:nonce");
        config.getNonce().setLeaseTtlSeconds(30L);
        config.getNonce().setLeaseRenewIntervalSeconds(10L);
        return config;
    }
}
