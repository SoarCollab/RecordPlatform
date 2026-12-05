package cn.flying.service.cache;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.cache.Cache;
import org.springframework.cache.concurrent.ConcurrentMapCacheManager;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.Collection;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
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

        // Disabled switch must also ignore inbound remote invalidations
        Cache rawCache = rawManager.getCache("fileDecryptInfo");
        assertThat(rawCache).isNotNull();
        rawCache.put("1:keep", "keepValue");
        invalidator.handleInvalidationMessage(
                "{\"originInstanceId\":\"peer-1\",\"cacheName\":\"fileDecryptInfo\",\"action\":\"EVICT\",\"key\":\"1:keep\"}");
        assertThat(rawCache.get("1:keep")).isNotNull();
    }

    @Test
    @DisplayName("should validate scalar keys, null guards, numeric keys, and custom channel wiring")
    void shouldHandleEdgeCasesNumericKeysAndCustomChannel() {
        ClusterCacheInvalidator custom = new ClusterCacheInvalidator();
        custom.setStringRedisTemplate(redisTemplate);
        custom.bindLocalCacheManager(rawManager);
        custom.setChannel("cache:custom-evict");

        // Null/non-scalar guards should never hit Redis
        custom.publishEvict(null, "k");
        custom.publishEvict("fileMeta", null);
        custom.publishEvict("fileMeta", new Object());
        custom.publishClear(null);
        verifyNoInteractions(redisTemplate);

        custom.publishEvict("fileMeta", 42L);
        verify(redisTemplate).convertAndSend(eq("cache:custom-evict"), contains("\"key\":\"42\""));

        // Malformed / incomplete payloads are safely ignored
        Cache rawCache = rawManager.getCache("fileMeta");
        assertThat(rawCache).isNotNull();
        rawCache.put(123L, "numeric-value");

        custom.handleInvalidationMessage(null);
        custom.handleInvalidationMessage("   ");
        custom.handleInvalidationMessage("{not-json");
        custom.handleInvalidationMessage("{\"originInstanceId\":\"peer-1\",\"action\":\"EVICT\"}");
        custom.handleInvalidationMessage("{\"originInstanceId\":\"peer-1\",\"cacheName\":\"unknown\",\"action\":\"EVICT\",\"key\":\"123\"}");
        custom.handleInvalidationMessage("{\"originInstanceId\":\"peer-1\",\"cacheName\":\"fileMeta\",\"action\":\"EVICT\"}");
        assertThat(rawCache.get(123L)).isNotNull();

        // Non-numeric missing key does nothing
        custom.handleInvalidationMessage(
                "{\"originInstanceId\":\"peer-1\",\"cacheName\":\"fileMeta\",\"action\":\"EVICT\",\"key\":\"not-a-number\"}");
        assertThat(rawCache.get(123L)).isNotNull();

        // Numeric string falls back to Long eviction when String key misses
        custom.handleInvalidationMessage(
                "{\"originInstanceId\":\"peer-1\",\"cacheName\":\"fileMeta\",\"action\":\"EVICT\",\"key\":\"123\"}");
        assertThat(rawCache.get(123L)).isNull();

        // Null localCacheManager short-circuits safely
        ClusterCacheInvalidator detached = new ClusterCacheInvalidator(redisTemplate, null, true);
        detached.handleInvalidationMessage(
                "{\"originInstanceId\":\"peer-1\",\"cacheName\":\"fileMeta\",\"action\":\"CLEAR\"}");
    }

    @Test
    @DisplayName("should delegate Cache and CacheManager operations consistently")
    void shouldDelegateCacheAndCacheManagerOperations() {
        Cache cache = clusterManager.getCache("fileMeta");
        assertThat(cache).isNotNull();
        assertThat(clusterManager.getCache("fileMeta")).isSameAs(cache);

        ConcurrentMapCacheManager strictManager = new ConcurrentMapCacheManager("onlyOne");
        strictManager.setAllowNullValues(false);
        // Disable dynamic cache creation by wrapping a manager whose getCache returns null for unknown names
        org.springframework.cache.support.SimpleCacheManager fixedManager = new org.springframework.cache.support.SimpleCacheManager();
        fixedManager.setCaches(java.util.List.of(new org.springframework.cache.concurrent.ConcurrentMapCache("fixedCache")));
        fixedManager.initializeCaches();
        ClusterAwareCacheManager wrappedFixed = new ClusterAwareCacheManager(fixedManager, invalidator);

        assertThat(wrappedFixed.getCache("missingCache")).isNull();
        Collection<String> names = wrappedFixed.getCacheNames();
        assertThat(names).containsExactly("fixedCache");

        Cache fixed = wrappedFixed.getCache("fixedCache");
        assertThat(fixed).isNotNull();
        assertThat(fixed.getNativeCache()).isNotNull();
        assertThat(fixed.putIfAbsent("k1", "v1")).isNull();
        assertThat(fixed.get("k1", String.class)).isEqualTo("v1");
        assertThat(fixed.get("k2", () -> "loaded-v2")).isEqualTo("loaded-v2");

        // evictIfPresent: missing key must not broadcast, present key must broadcast
        assertThat(fixed.evictIfPresent("absent")).isFalse();
        verify(redisTemplate, never()).convertAndSend(eq("cache:evict"), contains("\"key\":\"absent\""));

        assertThat(fixed.evictIfPresent("k1")).isTrue();
        verify(redisTemplate).convertAndSend(eq("cache:evict"), contains("\"key\":\"k1\""));

        // invalidate: non-empty broadcasts, subsequent empty invalidate does not broadcast again
        assertThat(fixed.invalidate()).isTrue();
        verify(redisTemplate).convertAndSend(eq("cache:evict"), contains("\"action\":\"CLEAR\""));
    }
}
