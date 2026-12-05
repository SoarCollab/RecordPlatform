package cn.flying.config;

import cn.flying.service.cache.ClusterAwareCacheManager;
import cn.flying.service.cache.ClusterCacheInvalidator;
import cn.flying.service.sse.SseEmitterManager;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.cache.caffeine.CaffeineCacheManager;
import org.springframework.context.SmartLifecycle;
import org.springframework.data.redis.connection.DefaultMessage;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.Subscription;
import org.springframework.data.redis.connection.SubscriptionListener;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 验证生产缓存名称合同不会重新创建用户文件列表缓存。
 */
class CacheConfigurationTest {

    /**
     * 用户文件列表必须直接读取事实源，同时保留其他独立缓存。
     */
    @Test
    void shouldNotConfigureUserFilesCache() {
        CacheManager cacheManager = new CacheConfiguration().cacheManager();

        assertThat(cacheManager.getCache("userFiles")).isNull();
        assertThat(cacheManager.getCache("fileDecryptInfo")).isNotNull();
        assertThat(cacheManager.getCache("transaction")).isNotNull();
    }

    /**
     * Verifies cluster invalidator wiring wraps Caffeine caches without restoring userFiles.
     */
    @Test
    void shouldWrapCachesWithClusterInvalidatorWhenPresent() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        ClusterCacheInvalidator invalidator = new ClusterCacheInvalidator(redisTemplate, null, true);

        StaticListableBeanFactory beanFactory = new StaticListableBeanFactory();
        beanFactory.addBean("clusterCacheInvalidator", invalidator);

        CacheManager cacheManager = new CacheConfiguration()
                .cacheManager(beanFactory.getBeanProvider(ClusterCacheInvalidator.class));

        assertThat(cacheManager).isInstanceOf(ClusterAwareCacheManager.class);
        assertThat(cacheManager.getCache("userFiles")).isNull();

        Cache decryptCache = cacheManager.getCache("fileDecryptInfo");
        assertThat(decryptCache).isNotNull();
        decryptCache.put("1:abc", "payload");
        decryptCache.evict("1:abc");

        verify(redisTemplate).convertAndSend(eq("cache:evict"), contains("\"cacheName\":\"fileDecryptInfo\""));
    }

    @Test
    void shouldReturnRawCaffeineCacheManagerWhenInvalidatorAbsent() {
        StaticListableBeanFactory emptyFactory = new StaticListableBeanFactory();
        CacheManager cacheManager = new CacheConfiguration()
                .cacheManager(emptyFactory.getBeanProvider(ClusterCacheInvalidator.class));

        assertThat(cacheManager).isInstanceOf(CaffeineCacheManager.class);
        assertThat(cacheManager.getCache("userFiles")).isNull();
    }

    @Test
    void shouldManageClusterMessagingLifecycleGracefully() {
        ClusterMessagingConfiguration config = new ClusterMessagingConfiguration();
        StaticListableBeanFactory emptyFactory = new StaticListableBeanFactory();

        SmartLifecycle disabledLifecycle = config.clusterRedisMessagingLifecycle(
                emptyFactory.getBeanProvider(RedisConnectionFactory.class),
                emptyFactory.getBeanProvider(SseEmitterManager.class),
                emptyFactory.getBeanProvider(ClusterCacheInvalidator.class),
                "sse:tenant:",
                "cache:evict");
        disabledLifecycle.start();
        assertThat(disabledLifecycle.isRunning()).isFalse();
        disabledLifecycle.stop();

        RedisConnectionFactory connectionFactory = mock(RedisConnectionFactory.class);
        RedisConnection connection = mock(RedisConnection.class);
        Subscription subscription = mock(Subscription.class);
        AtomicReference<MessageListener> listenerRef = new AtomicReference<>();
        CountDownLatch closedLatch = new CountDownLatch(1);
        when(connectionFactory.getConnection()).thenReturn(connection);
        when(connection.getSubscription()).thenReturn(subscription);
        when(connection.isSubscribed()).thenAnswer(inv -> listenerRef.get() != null);
        when(subscription.isAlive()).thenReturn(true);
        doAnswer(inv -> {
            MessageListener listener = inv.getArgument(0);
            listenerRef.set(listener);
            byte[][] patterns = new byte[inv.getArguments().length - 1][];
            for (int i = 1; i < inv.getArguments().length; i++) {
                patterns[i - 1] = inv.getArgument(i);
            }
            if (listener instanceof SubscriptionListener subListener) {
                CompletableFuture.runAsync(() -> {
                    for (byte[] pattern : patterns) {
                        subListener.onPatternSubscribed(pattern, 1L);
                    }
                });
            }
            closedLatch.await(5, TimeUnit.SECONDS);
            return null;
        }).when(connection).pSubscribe(any(MessageListener.class), any());
        doAnswer(inv -> {
            byte[][] channels = new byte[inv.getArguments().length][];
            for (int i = 0; i < inv.getArguments().length; i++) {
                channels[i] = inv.getArgument(i);
            }
            if (listenerRef.get() instanceof SubscriptionListener subListener) {
                CompletableFuture.runAsync(() -> {
                    for (byte[] channel : channels) {
                        subListener.onChannelSubscribed(channel, 1L);
                    }
                });
            }
            return null;
        }).when(subscription).subscribe(any());
        doAnswer(inv -> {
            closedLatch.countDown();
            return null;
        }).when(subscription).close();
        doAnswer(inv -> {
            closedLatch.countDown();
            return null;
        }).when(connection).close();

        StaticListableBeanFactory wiredFactory = new StaticListableBeanFactory();
        wiredFactory.addBean("redisConnectionFactory", connectionFactory);
        wiredFactory.addBean("sseEmitterManager", new SseEmitterManager());
        wiredFactory.addBean("clusterCacheInvalidator", new ClusterCacheInvalidator());

        SmartLifecycle activeLifecycle = config.clusterRedisMessagingLifecycle(
                wiredFactory.getBeanProvider(RedisConnectionFactory.class),
                wiredFactory.getBeanProvider(SseEmitterManager.class),
                wiredFactory.getBeanProvider(ClusterCacheInvalidator.class),
                "sse:tenant:",
                "cache:evict");
        try {
            activeLifecycle.start();
            assertThat(activeLifecycle.isRunning()).isTrue();
            activeLifecycle.start(); // idempotent start
            assertThat(activeLifecycle.isRunning()).isTrue();

            MessageListener dispatched = listenerRef.get();
            assertThat(dispatched).isNotNull();
            dispatched.onMessage(
                    new DefaultMessage("sse:tenant:1".getBytes(StandardCharsets.UTF_8), "{}".getBytes(StandardCharsets.UTF_8)),
                    "sse:tenant:*".getBytes(StandardCharsets.UTF_8));
            dispatched.onMessage(
                    new DefaultMessage("cache:evict".getBytes(StandardCharsets.UTF_8), "{}".getBytes(StandardCharsets.UTF_8)),
                    null);
        } finally {
            activeLifecycle.stop();
        }
        assertThat(activeLifecycle.isRunning()).isFalse();

        // Failing start cleans up and keeps running == false
        RedisConnectionFactory brokenFactory = mock(RedisConnectionFactory.class);
        when(brokenFactory.getConnection()).thenThrow(new RuntimeException("Redis unreachable"));
        StaticListableBeanFactory brokenListable = new StaticListableBeanFactory();
        brokenListable.addBean("redisConnectionFactory", brokenFactory);
        SmartLifecycle failingLifecycle = config.clusterRedisMessagingLifecycle(
                brokenListable.getBeanProvider(RedisConnectionFactory.class),
                wiredFactory.getBeanProvider(SseEmitterManager.class),
                wiredFactory.getBeanProvider(ClusterCacheInvalidator.class),
                "sse:tenant:",
                "cache:evict");
        org.junit.jupiter.api.Assertions.assertThrows(RuntimeException.class, failingLifecycle::start);
        assertThat(failingLifecycle.isRunning()).isFalse();
    }
}
