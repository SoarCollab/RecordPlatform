package cn.flying.config;

import cn.flying.service.cache.ClusterAwareCacheManager;
import cn.flying.service.cache.ClusterCacheInvalidator;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.cache.CacheManager;
import org.springframework.cache.annotation.EnableCaching;
import org.springframework.cache.caffeine.CaffeineCacheManager;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * 缓存配置 - CQRS 读模型优化
 * <p>
 * 使用 Caffeine 作为本地缓存（L1 Cache），为 CQRS Query 操作提供高性能读取，
 * 并通过 {@link ClusterCacheInvalidator} 广播跨节点驱逐通知。
 * </p>
 *
 * <h3>缓存分类</h3>
 * <ul>
 *   <li><b>Query 缓存</b>：fileDecryptInfo, fileAddress - 高命中率读操作</li>
 *   <li><b>元数据缓存</b>：fileMeta, fileList - 文件元信息</li>
 * </ul>
 *
 * <h3>缓存策略</h3>
 * <ul>
 *   <li>默认 TTL：30 分钟（平衡一致性与性能）</li>
 *   <li>最大容量：10,000 条目</li>
 *   <li>写后过期：防止缓存数据过期</li>
 * </ul>
 *
 * @see cn.flying.service.FileQueryService CQRS Query 服务
 */
@Configuration
@EnableCaching
public class CacheConfiguration {

    /**
     * CQRS 读模型缓存名称
     */
    public static final String CACHE_FILE_DECRYPT_INFO = "fileDecryptInfo";
    public static final String CACHE_FILE_ADDRESS = "fileAddress";
    public static final String CACHE_FILE_META = "fileMeta";
    public static final String CACHE_FILE_LIST = "fileList";
    public static final String CACHE_TRANSACTION = "transaction";

    /**
     * Builds the standalone Caffeine cache manager (retained for direct unit tests).
     */
    public CacheManager cacheManager() {
        return createCaffeineCacheManager();
    }

    /**
     * Builds the production CacheManager wrapped with Redis cluster invalidation when available.
     */
    @Bean
    public CacheManager cacheManager(ObjectProvider<ClusterCacheInvalidator> invalidatorProvider) {
        CaffeineCacheManager localManager = createCaffeineCacheManager();
        ClusterCacheInvalidator invalidator = invalidatorProvider.getIfAvailable();
        if (invalidator == null) {
            return localManager;
        }
        invalidator.bindLocalCacheManager(localManager);
        return new ClusterAwareCacheManager(localManager, invalidator);
    }

    private CaffeineCacheManager createCaffeineCacheManager() {
        CaffeineCacheManager manager = new CaffeineCacheManager();
        manager.setCaffeine(Caffeine.newBuilder()
                .expireAfterWrite(30, TimeUnit.MINUTES)
                .maximumSize(10000)
                .recordStats());
        manager.setCacheNames(List.of(
                // CQRS Query 缓存
                CACHE_FILE_DECRYPT_INFO,
                CACHE_FILE_ADDRESS,
                CACHE_TRANSACTION,
                // 元数据缓存
                CACHE_FILE_META,
                CACHE_FILE_LIST
        ));
        return manager;
    }
}
