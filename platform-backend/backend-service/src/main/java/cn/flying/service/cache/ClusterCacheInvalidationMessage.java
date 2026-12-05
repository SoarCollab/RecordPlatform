package cn.flying.service.cache;

/**
 * Cross-instance Caffeine L1 cache invalidation event delivered over Redis Pub/Sub.
 */
public record ClusterCacheInvalidationMessage(
        String originInstanceId,
        String cacheName,
        Action action,
        String key
) {

    /**
     * Invalidation operation applied to the local Caffeine cache on peer instances.
     */
    public enum Action {
        EVICT,
        CLEAR
    }
}
