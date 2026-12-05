package cn.flying.service.cache;

import cn.flying.common.util.JsonConverter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * Broadcasts local L1 cache evictions across backend instances over Redis Pub/Sub and applies
 * remote invalidations directly to the underlying Caffeine cache without re-broadcasting.
 */
@Slf4j
@Component
public class ClusterCacheInvalidator {

    private final String instanceId = UUID.randomUUID().toString();
    private StringRedisTemplate stringRedisTemplate;
    private volatile CacheManager localCacheManager;

    @Value("${record-platform.cache.cluster-invalidation.enabled:true}")
    private boolean enabled = true;

    @Value("${record-platform.cache.cluster-invalidation.channel:cache:evict}")
    private String channel = "cache:evict";

    public ClusterCacheInvalidator() {
    }

    /**
     * Creates an invalidator bound directly to Redis and a local CacheManager (used in tests).
     */
    public ClusterCacheInvalidator(StringRedisTemplate stringRedisTemplate,
                                   CacheManager localCacheManager,
                                   boolean enabled) {
        this.stringRedisTemplate = stringRedisTemplate;
        this.localCacheManager = localCacheManager;
        this.enabled = enabled;
    }

    /**
     * Optionally injects StringRedisTemplate so non-Redis test slices stay functional.
     */
    @Autowired(required = false)
    public void setStringRedisTemplate(StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /**
     * Binds the underlying unwrapped local CacheManager so incoming invalidations never loop back to Redis.
     */
    public void bindLocalCacheManager(CacheManager localCacheManager) {
        this.localCacheManager = localCacheManager;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public void setChannel(String channel) {
        this.channel = channel;
    }

    public String getInstanceId() {
        return instanceId;
    }

    /**
     * Publishes a single-key eviction notice to peer instances.
     */
    public void publishEvict(String cacheName, Object key) {
        if (!isActive() || cacheName == null || key == null) {
            return;
        }
        String serializedKey = serializeScalarKey(key);
        if (serializedKey == null) {
            log.debug("Skipping cluster cache eviction broadcast for non-scalar key type: cache={}, type={}",
                    cacheName, key.getClass().getName());
            return;
        }
        publish(new ClusterCacheInvalidationMessage(
                instanceId, cacheName, ClusterCacheInvalidationMessage.Action.EVICT, serializedKey));
    }

    /**
     * Publishes a cache-wide clear notice to peer instances.
     */
    public void publishClear(String cacheName) {
        if (!isActive() || cacheName == null) {
            return;
        }
        publish(new ClusterCacheInvalidationMessage(
                instanceId, cacheName, ClusterCacheInvalidationMessage.Action.CLEAR, null));
    }

    /**
     * Applies a peer invalidation message to the raw local Caffeine cache without re-broadcasting.
     */
    public void handleInvalidationMessage(String rawMessage) {
        if (!enabled) {
            return;
        }
        if (rawMessage == null || rawMessage.isBlank()) {
            return;
        }
        ClusterCacheInvalidationMessage message;
        try {
            message = JsonConverter.parse(rawMessage, ClusterCacheInvalidationMessage.class);
        } catch (Exception e) {
            log.warn("Failed to parse cluster cache invalidation message: {}", e.getMessage());
            return;
        }
        if (message == null || message.cacheName() == null || message.action() == null) {
            return;
        }
        if (instanceId.equals(message.originInstanceId())) {
            return;
        }
        CacheManager targetManager = localCacheManager;
        if (targetManager == null) {
            return;
        }
        Cache cache = targetManager.getCache(message.cacheName());
        if (cache == null) {
            return;
        }

        switch (message.action()) {
            case EVICT -> evictLocalKey(cache, message.key());
            case CLEAR -> cache.clear();
        }
    }

    private void evictLocalKey(Cache cache, String key) {
        if (key == null) {
            return;
        }
        if (!cache.evictIfPresent(key)) {
            Long numericKey = tryParseLong(key);
            if (numericKey != null) {
                cache.evictIfPresent(numericKey);
            }
        }
    }

    private Long tryParseLong(String value) {
        try {
            return Long.valueOf(value);
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private boolean isActive() {
        return enabled && stringRedisTemplate != null;
    }

    private String serializeScalarKey(Object key) {
        if (key instanceof CharSequence || key instanceof Number || key instanceof Boolean
                || key instanceof Character || key instanceof UUID) {
            return String.valueOf(key);
        }
        return null;
    }

    private void publish(ClusterCacheInvalidationMessage message) {
        try {
            String json = JsonConverter.toJson(message);
            if (json != null) {
                stringRedisTemplate.convertAndSend(channel, json);
            }
        } catch (Exception e) {
            log.warn("Failed to publish cluster cache invalidation for cache {}: {}",
                    message.cacheName(), e.getMessage());
        }
    }
}
