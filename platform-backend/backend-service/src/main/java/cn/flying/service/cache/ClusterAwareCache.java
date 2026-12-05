package cn.flying.service.cache;

import org.springframework.cache.Cache;

import java.util.concurrent.Callable;

/**
 * Cache decorator that broadcasts local evict and clear operations to cluster peers.
 */
public class ClusterAwareCache implements Cache {

    private final Cache delegate;
    private final ClusterCacheInvalidator invalidator;

    public ClusterAwareCache(Cache delegate, ClusterCacheInvalidator invalidator) {
        this.delegate = delegate;
        this.invalidator = invalidator;
    }

    @Override
    public String getName() {
        return delegate.getName();
    }

    @Override
    public Object getNativeCache() {
        return delegate.getNativeCache();
    }

    @Override
    public ValueWrapper get(Object key) {
        return delegate.get(key);
    }

    @Override
    public <T> T get(Object key, Class<T> type) {
        return delegate.get(key, type);
    }

    @Override
    public <T> T get(Object key, Callable<T> valueLoader) {
        return delegate.get(key, valueLoader);
    }

    @Override
    public void put(Object key, Object value) {
        delegate.put(key, value);
    }

    @Override
    public ValueWrapper putIfAbsent(Object key, Object value) {
        return delegate.putIfAbsent(key, value);
    }

    @Override
    public void evict(Object key) {
        delegate.evict(key);
        invalidator.publishEvict(getName(), key);
    }

    @Override
    public boolean evictIfPresent(Object key) {
        boolean evicted = delegate.evictIfPresent(key);
        if (evicted) {
            invalidator.publishEvict(getName(), key);
        }
        return evicted;
    }

    @Override
    public void clear() {
        delegate.clear();
        invalidator.publishClear(getName());
    }

    @Override
    public boolean invalidate() {
        boolean invalidated = delegate.invalidate();
        if (invalidated) {
            invalidator.publishClear(getName());
        }
        return invalidated;
    }
}
