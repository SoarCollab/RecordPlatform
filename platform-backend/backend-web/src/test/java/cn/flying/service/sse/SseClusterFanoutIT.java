package cn.flying.service.sse;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.PatternTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Collection;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Proves cross-instance SSE Pub/Sub fan-out, connection revocation, and distributed online presence
 * across two independent SseEmitterManager nodes backed by a real Redis container.
 */
@Testcontainers(disabledWithoutDocker = false)
class SseClusterFanoutIT {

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
    void fansOutEventsPresenceAndRevocationAcrossTwoNodes() throws Exception {
        SseEmitterManager nodeA = new SseEmitterManager(redisTemplate, true);
        SseEmitterManager nodeB = new SseEmitterManager(redisTemplate, true);

        RedisMessageListenerContainer container = new RedisMessageListenerContainer();
        container.setConnectionFactory(connectionFactory);
        MessageListener listener = (message, pattern) -> {
            String body = new String(message.getBody(), StandardCharsets.UTF_8);
            nodeA.handleClusterMessage(body);
            nodeB.handleClusterMessage(body);
        };
        container.addMessageListener(listener, new PatternTopic("sse:tenant:*"));
        container.afterPropertiesSet();
        container.start();

        try {
            // Wait briefly for Redis subscription activation
            Thread.sleep(200);

            // User 200 connects only to nodeB
            SseEmitter emitterB = nodeB.createConnection(1L, 200L, "conn-b");

            // nodeA sees user 200 online via Redis ZSet
            assertThat(nodeA.isOnline(1L, 200L)).isTrue();
            assertThat(nodeA.getOnlineCount(1L)).isEqualTo(1);

            // nodeA sends targeted event -> nodeB emitter receives it
            nodeA.sendToUser(1L, 200L, SseEvent.of(SseEventType.NEW_MESSAGE, "hello-from-node-a"));
            awaitCondition(() -> readEarlyEvents(emitterB).contains("hello-from-node-a"), Duration.ofSeconds(5));

            // nodeA broadcasts to tenant -> nodeB emitter receives it
            nodeA.broadcastToTenant(1L, SseEvent.of(SseEventType.NEW_ANNOUNCEMENT, "tenant-wide-notice"));
            awaitCondition(() -> readEarlyEvents(emitterB).contains("tenant-wide-notice"), Duration.ofSeconds(5));

            // nodeA revokes user connections -> nodeB connection closes and presence clears
            nodeA.closeUserConnections(1L, 200L);
            awaitCondition(() -> nodeB.getUserConnectionCount(1L, 200L) == 0, Duration.ofSeconds(5));
            assertThat(nodeA.isOnline(1L, 200L)).isFalse();
            assertThat(nodeA.getOnlineCount(1L)).isZero();
        } finally {
            container.stop();
            container.destroy();
        }
    }

    @Test
    void disablesCrossNodeFanoutWhenClusterSwitchTurnedOff() throws Exception {
        SseEmitterManager nodeA = new SseEmitterManager(redisTemplate, false);
        SseEmitterManager nodeB = new SseEmitterManager(redisTemplate, false);

        RedisMessageListenerContainer container = new RedisMessageListenerContainer();
        container.setConnectionFactory(connectionFactory);
        MessageListener listener = (message, pattern) -> {
            String body = new String(message.getBody(), StandardCharsets.UTF_8);
            nodeA.handleClusterMessage(body);
            nodeB.handleClusterMessage(body);
        };
        container.addMessageListener(listener, new PatternTopic("sse:tenant:*"));
        container.afterPropertiesSet();
        container.start();

        try {
            Thread.sleep(200);
            SseEmitter emitterB = nodeB.createConnection(1L, 201L, "conn-b-off");

            assertThat(nodeA.isOnline(1L, 201L)).isFalse();
            nodeA.sendToUser(1L, 201L, SseEvent.of(SseEventType.NEW_MESSAGE, "should-not-cross"));
            TimeUnit.MILLISECONDS.sleep(300);
            assertThat(readEarlyEvents(emitterB)).doesNotContain("should-not-cross");
        } finally {
            container.stop();
            container.destroy();
        }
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

    @SuppressWarnings("unchecked")
    private static String readEarlyEvents(SseEmitter emitter) {
        Collection<ResponseBodyEmitter.DataWithMediaType> attempts =
                (Collection<ResponseBodyEmitter.DataWithMediaType>) ReflectionTestUtils.getField(
                        emitter, "earlySendAttempts");
        if (attempts == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (ResponseBodyEmitter.DataWithMediaType item : attempts) {
            sb.append(item.getData());
        }
        return sb.toString();
    }
}
