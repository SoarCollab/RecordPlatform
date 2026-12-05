package cn.flying.service.cache;

import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;

import java.util.Collection;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * CacheManager decorator that wraps underlying local caches with {@link ClusterAwareCache}.
 */
public class ClusterAwareCacheManager implements CacheManager {

    private final CacheManager delegate;
    private final ClusterCacheInvalidator invalidator;
    private final ConcurrentMap<String, Cache> wrappedCaches = new ConcurrentHashMap<>();

    public ClusterAwareCacheManager(CacheManager delegate, ClusterCacheInvalidator invalidator) {
        this.delegate = delegate;
        this.invalidator = invalidator;
    }

    @Override
    public Cache getCache(String name) {
        Cache existing = wrappedCaches.get(name);
        if (existing != null) {
            return existing;
        }
        Cache rawCache = delegate.getCache(name);
        if (rawCache == null) {
            return null;
        }
        return wrappedCaches.computeIfAbsent(name, ignored -> new ClusterAwareCache(rawCache, invalidator));
    }

    @Override
    public Collection<String> getCacheNames() {
        return delegate.getCacheNames();
    }
}
