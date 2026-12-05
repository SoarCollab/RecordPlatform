package cn.flying.fisco_bcos.adapter.impl;

import cn.flying.fisco_bcos.config.BsnBesuConfig;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import org.web3j.crypto.Credentials;
import org.web3j.crypto.Hash;

import java.io.IOException;
import java.math.BigInteger;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Integration tests verifying single-writer lease exclusion, monotonic fencing tokens,
 * and rolling-update state handoff against a real Redis container.
 */
@Testcontainers(disabledWithoutDocker = false)
class BsnBesuRedisNonceStateStoreIT {

    private static final int REDIS_PORT = 6379;
    private static final long CHAIN_ID = 1337L;
    private static final Credentials FIRST_CREDENTIALS = Credentials.create("1".repeat(64));
    private static final Credentials SECOND_CREDENTIALS = Credentials.create("2".repeat(64));

    @Container
    private static final GenericContainer<?> REDIS = new GenericContainer<>(
            DockerImageName.parse("redis:7.4.9-alpine"))
            .withExposedPorts(REDIS_PORT)
            .waitingFor(Wait.forListeningPort());

    private static LettuceConnectionFactory connectionFactory;
    private static StringRedisTemplate redisTemplate;

    @BeforeAll
    static void initRedis() {
        connectionFactory = new LettuceConnectionFactory(
                new RedisStandaloneConfiguration(REDIS.getHost(), REDIS.getMappedPort(REDIS_PORT)));
        connectionFactory.afterPropertiesSet();
        connectionFactory.start();
        redisTemplate = new StringRedisTemplate(connectionFactory);
        redisTemplate.afterPropertiesSet();
    }

    @AfterAll
    static void closeRedis() {
        if (connectionFactory != null) {
            connectionFactory.destroy();
        }
    }

    @BeforeEach
    void flushDatabase() {
        try (RedisConnection connection = connectionFactory.getConnection()) {
            connection.serverCommands().flushDb();
        }
    }

    @Test
    @DisplayName("should exclude competing writer for same signer and allow controlled handover with higher fencing token")
    void shouldExcludeCompetingWriterAndHandoverMonotonically() throws Exception {
        BsnBesuRedisNonceStateStore primary = newStore(CHAIN_ID, FIRST_CREDENTIALS, 30L, 10L);
        BsnBesuRedisNonceStateStore competing = newStore(CHAIN_ID, FIRST_CREDENTIALS, 30L, 10L);

        primary.initialize();
        try {
            assertThat(primary.load(FIRST_CREDENTIALS.getAddress())).isNull();
            BsnBesuNonceStateStore.PersistedState firstState = acceptedState(11);
            primary.save(FIRST_CREDENTIALS.getAddress(), firstState);

            assertThatThrownBy(competing::initialize)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("另一个 writer");

            long firstToken = primary.getFencingToken();
            primary.close();

            BsnBesuRedisNonceStateStore rollingReplacement =
                    newStore(CHAIN_ID, FIRST_CREDENTIALS, 30L, 10L);
            rollingReplacement.initialize();
            try {
                assertThat(rollingReplacement.getFencingToken()).isGreaterThan(firstToken);
                assertThat(rollingReplacement.load(FIRST_CREDENTIALS.getAddress()))
                        .isEqualTo(firstState);
            } finally {
                rollingReplacement.close();
            }
        } finally {
            competing.close();
            primary.close();
        }
    }

    @Test
    @DisplayName("should fence stale writer after lease expiry and replacement takeover")
    void shouldFenceStaleWriterAfterLeaseExpiry() throws Exception {
        // Use a short lease TTL and manually verify fencing once expired/replaced.
        BsnBesuRedisNonceStateStore oldWriter = newStore(CHAIN_ID, FIRST_CREDENTIALS, 3L, 2L);
        oldWriter.initialize();
        try {
            oldWriter.save(FIRST_CREDENTIALS.getAddress(), acceptedState(5));
            oldWriter.pauseRenewalForTesting();
            String leaseKey = "fisco:bsn-besu:nonce:{" + CHAIN_ID + ":"
                    + FIRST_CREDENTIALS.getAddress().substring(2).toLowerCase() + "}:lease";

            // Wait for the short lease TTL to expire naturally without external deletion of state/fence.
            long deadline = System.nanoTime() + Duration.ofSeconds(6).toNanos();
            while (Boolean.TRUE.equals(redisTemplate.hasKey(leaseKey))
                    && System.nanoTime() < deadline) {
                Thread.sleep(200L);
            }
            assertThat(redisTemplate.hasKey(leaseKey)).isFalse();

            BsnBesuRedisNonceStateStore newWriter = newStore(CHAIN_ID, FIRST_CREDENTIALS, 30L, 10L);
            newWriter.initialize();
            try {
                assertThat(newWriter.getFencingToken()).isGreaterThan(oldWriter.getFencingToken());
                assertThat(newWriter.load(FIRST_CREDENTIALS.getAddress())).isEqualTo(acceptedState(5));
                newWriter.save(FIRST_CREDENTIALS.getAddress(), acceptedState(6));

                // Stale old writer must fail closed on subsequent write even if it attempts save().
                assertThatThrownBy(() -> oldWriter.save(FIRST_CREDENTIALS.getAddress(), acceptedState(7)))
                        .isInstanceOf(IOException.class)
                        .hasMessageContaining("lease is not held");
            } finally {
                newWriter.close();
            }
        } finally {
            oldWriter.close();
        }
    }

    @Test
    @DisplayName("should isolate locks and state per chainId and signer")
    void shouldIsolateStateByChainAndSigner() throws Exception {
        BsnBesuRedisNonceStateStore signerA = newStore(CHAIN_ID, FIRST_CREDENTIALS, 30L, 10L);
        BsnBesuRedisNonceStateStore signerB = newStore(CHAIN_ID, SECOND_CREDENTIALS, 30L, 10L);
        BsnBesuRedisNonceStateStore otherChain = newStore(CHAIN_ID + 1, FIRST_CREDENTIALS, 30L, 10L);

        signerA.initialize();
        signerB.initialize();
        otherChain.initialize();
        try {
            signerA.save(FIRST_CREDENTIALS.getAddress(), acceptedState(1));
            signerB.save(SECOND_CREDENTIALS.getAddress(), acceptedState(20));
            otherChain.save(FIRST_CREDENTIALS.getAddress(), acceptedState(300));

            assertThat(signerA.load(FIRST_CREDENTIALS.getAddress()).nextNonce())
                    .isEqualTo(BigInteger.valueOf(2));
            assertThat(signerB.load(SECOND_CREDENTIALS.getAddress()).nextNonce())
                    .isEqualTo(BigInteger.valueOf(21));
            assertThat(otherChain.load(FIRST_CREDENTIALS.getAddress()).nextNonce())
                    .isEqualTo(BigInteger.valueOf(301));
        } finally {
            signerA.close();
            signerB.close();
            otherChain.close();
        }
    }

    private static BsnBesuRedisNonceStateStore newStore(
            long chainId,
            Credentials credentials,
            long leaseTtlSeconds,
            long renewIntervalSeconds
    ) {
        BsnBesuConfig config = new BsnBesuConfig();
        config.setChainId(chainId);
        config.getNonce().setStoreType("redis");
        config.getNonce().setKeyPrefix("fisco:bsn-besu:nonce");
        config.getNonce().setLeaseTtlSeconds(leaseTtlSeconds);
        config.getNonce().setLeaseRenewIntervalSeconds(renewIntervalSeconds);
        return new BsnBesuRedisNonceStateStore(config, credentials, redisTemplate);
    }

    private static BsnBesuNonceStateStore.PersistedState acceptedState(long nonce) {
        String txHash = Hash.sha3("tx-" + nonce);
        return new BsnBesuNonceStateStore.PersistedState(
                BigInteger.valueOf(nonce + 1),
                BigInteger.valueOf(nonce),
                BsnBesuNonceStateStore.Outcome.ACCEPTED,
                txHash,
                txHash
        );
    }
}
