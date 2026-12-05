package cn.flying.service.cache;

import cn.flying.config.CacheConfiguration;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Proves L1 Caffeine cache evictions and clears propagate across two independent backend nodes
 * over Redis Pub/Sub.
 */
@Testcontainers(disabledWithoutDocker = false)
class ClusterCacheInvalidationIT {

    @Container
    private static final GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse("redis:7-alpine"))
            .withExposedPorts(6379);

    private static LettuceConnectionFactory connectionFactory;
    private static StringRedisTemplate redisTemplate;

    /** Connects a real StringRedisTemplate to the isolated Redis container. */
    @BeforeAll
    static void connectRedis() {
        RedisStandaloneConfiguration configuration = new RedisStandaloneConfiguration(
                REDIS.getHost(), REDIS.getMappedPort(6379));
        connectionFactory = new LettuceConnectionFactory(configuration);
        connectionFactory.afterPropertiesSet();
        connectionFactory.start();
        redisTemplate = new StringRedisTemplate(connectionFactory);
        redisTemplate.afterPropertiesSet();
    }

    /** Clears Redis state before each test. */
    @BeforeEach
    void flushRedis() {
        redisTemplate.execute((RedisCallback<Void>) connection -> {
            connection.serverCommands().flushDb();
            return null;
        });
    }

    /** Releases Lettuce resources after tests. */
    @AfterAll
    static void disconnectRedis() {
        if (connectionFactory != null) {
            connectionFactory.destroy();
        }
    }

    @Test
    void evictsAndClearsAcrossTwoCaffeineNodesViaRedisPubSub() throws Exception {
        ClusterCacheInvalidator invalidatorA = new ClusterCacheInvalidator(redisTemplate, null, true);
        ClusterCacheInvalidator invalidatorB = new ClusterCacheInvalidator(redisTemplate, null, true);

        CacheManager nodeA = buildNodeCacheManager(invalidatorA);
        CacheManager nodeB = buildNodeCacheManager(invalidatorB);

        RedisMessageListenerContainer container = new RedisMessageListenerContainer();
        container.setConnectionFactory(connectionFactory);
        MessageListener listener = (message, pattern) -> {
            String body = new String(message.getBody(), StandardCharsets.UTF_8);
            invalidatorA.handleInvalidationMessage(body);
            invalidatorB.handleInvalidationMessage(body);
        };
        container.addMessageListener(listener, new ChannelTopic("cache:evict"));
        container.afterPropertiesSet();
        container.start();

        try {
            Thread.sleep(200);

            Cache cacheA = nodeA.getCache(CacheConfiguration.CACHE_FILE_DECRYPT_INFO);
            Cache cacheB = nodeB.getCache(CacheConfiguration.CACHE_FILE_DECRYPT_INFO);
            Cache metaB = nodeB.getCache(CacheConfiguration.CACHE_FILE_META);
            assertThat(cacheA).isNotNull();
            assertThat(cacheB).isNotNull();
            assertThat(metaB).isNotNull();

            cacheA.put("1:hashA", "valA");
            cacheB.put("1:hashA", "valA");
            cacheB.put("1:hashKeep", "valKeep");
            metaB.put("metaKey", "metaVal");

            // Evicting 1:hashA on nodeA removes it on nodeB while keeping 1:hashKeep and fileMeta intact
            cacheA.evict("1:hashA");
            awaitCondition(() -> cacheB.get("1:hashA") == null, Duration.ofSeconds(5));
            assertThat(cacheB.get("1:hashKeep", String.class)).isEqualTo("valKeep");
            assertThat(metaB.get("metaKey", String.class)).isEqualTo("metaVal");

            // Clearing fileDecryptInfo on nodeA clears fileDecryptInfo on nodeB without affecting fileMeta
            cacheA.clear();
            awaitCondition(() -> cacheB.get("1:hashKeep") == null, Duration.ofSeconds(5));
            assertThat(metaB.get("metaKey", String.class)).isEqualTo("metaVal");
        } finally {
            container.stop();
            container.destroy();
        }
    }

    private static CacheManager buildNodeCacheManager(ClusterCacheInvalidator invalidator) {
        StaticListableBeanFactory beanFactory = new StaticListableBeanFactory();
        beanFactory.addBean("clusterCacheInvalidator", invalidator);
        return new CacheConfiguration().cacheManager(beanFactory.getBeanProvider(ClusterCacheInvalidator.class));
    }

    private static void awaitCondition(BooleanSupplier condition, Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            TimeUnit.MILLISECONDS.sleep(25);
        }
        assertThat(condition.getAsBoolean()).isTrue();
    }
}
