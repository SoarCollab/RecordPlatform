package cn.flying.config;

import cn.flying.service.cache.ClusterAwareCacheManager;
import cn.flying.service.cache.ClusterCacheInvalidator;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.data.redis.core.StringRedisTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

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
}
