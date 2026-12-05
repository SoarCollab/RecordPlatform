package cn.flying.service.cache;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.cache.Cache;
import org.springframework.cache.concurrent.ConcurrentMapCacheManager;
import org.springframework.data.redis.core.StringRedisTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@DisplayName("ClusterCacheInvalidator Tests")
class ClusterCacheInvalidatorTest {

    private StringRedisTemplate redisTemplate;
    private ConcurrentMapCacheManager rawManager;
    private ClusterCacheInvalidator invalidator;
    private ClusterAwareCacheManager clusterManager;

    @BeforeEach
    void setUp() {
        redisTemplate = mock(StringRedisTemplate.class);
        rawManager = new ConcurrentMapCacheManager("fileDecryptInfo", "fileMeta");
        invalidator = new ClusterCacheInvalidator(redisTemplate, rawManager, true);
        clusterManager = new ClusterAwareCacheManager(rawManager, invalidator);
    }

    @Test
    @DisplayName("should publish eviction on local evict and clear without failing on Redis error")
    void shouldPublishEvictAndClear() {
        Cache cache = clusterManager.getCache("fileDecryptInfo");
        assertThat(cache).isNotNull();

        cache.put("1:abc", "secret");
        cache.evict("1:abc");
        assertThat(cache.get("1:abc")).isNull();
        verify(redisTemplate).convertAndSend(eq("cache:evict"), contains("\"action\":\"EVICT\""));

        cache.clear();
        verify(redisTemplate).convertAndSend(eq("cache:evict"), contains("\"action\":\"CLEAR\""));

        // Redis outage degrades gracefully without throwing
        doThrow(new RuntimeException("Redis down")).when(redisTemplate).convertAndSend(anyString(), anyString());
        cache.put("1:def", "secret2");
        cache.evict("1:def");
        assertThat(cache.get("1:def")).isNull();
    }

    @Test
    @DisplayName("should ignore self messages and evict peer messages without re-publishing")
    void shouldHandleRemoteMessageWithoutLoopback() {
        Cache rawCache = rawManager.getCache("fileMeta");
        assertThat(rawCache).isNotNull();
        rawCache.put("hash-1", "meta-1");
        rawCache.put("hash-2", "meta-2");

        // Self message must be ignored
        String selfMsg = String.format(
                "{\"originInstanceId\":\"%s\",\"cacheName\":\"fileMeta\",\"action\":\"EVICT\",\"key\":\"hash-1\"}",
                invalidator.getInstanceId());
        invalidator.handleInvalidationMessage(selfMsg);
        assertThat(rawCache.get("hash-1")).isNotNull();

        // Peer EVICT removes only targeted key and never publishes back to Redis
        String peerEvict = "{\"originInstanceId\":\"peer-1\",\"cacheName\":\"fileMeta\",\"action\":\"EVICT\",\"key\":\"hash-1\"}";
        invalidator.handleInvalidationMessage(peerEvict);
        assertThat(rawCache.get("hash-1")).isNull();
        assertThat(rawCache.get("hash-2")).isNotNull();
        verifyNoInteractions(redisTemplate);

        // Peer CLEAR empties cache without publishing back
        String peerClear = "{\"originInstanceId\":\"peer-1\",\"cacheName\":\"fileMeta\",\"action\":\"CLEAR\"}";
        invalidator.handleInvalidationMessage(peerClear);
        assertThat(rawCache.get("hash-2")).isNull();
        verifyNoInteractions(redisTemplate);
    }

    @Test
    @DisplayName("should not broadcast when cluster invalidation switch is disabled")
    void shouldSkipBroadcastWhenDisabled() {
        invalidator.setEnabled(false);
        Cache cache = clusterManager.getCache("fileDecryptInfo");
        assertThat(cache).isNotNull();

        cache.put("1:off", "value");
        cache.evict("1:off");
        cache.clear();

        assertThat(cache.get("1:off")).isNull();
        verifyNoInteractions(redisTemplate);
    }
}
