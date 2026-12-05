package cn.flying.config;

import cn.flying.service.cache.ClusterCacheInvalidator;
import cn.flying.service.sse.SseEmitterManager;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.PatternTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

import java.nio.charset.StandardCharsets;

/**
 * Registers Redis Pub/Sub subscriptions for cross-instance SSE fan-out and L1 cache invalidation.
 * Uses SmartLifecycle + ObjectProvider so slices that exclude Redis remain completely unaffected.
 */
@Slf4j
@Configuration
@ConditionalOnProperty(name = "record-platform.cluster-messaging.enabled", havingValue = "true", matchIfMissing = true)
public class ClusterMessagingConfiguration {

    /**
     * Starts a RedisMessageListenerContainer when a RedisConnectionFactory is present in the context.
     */
    @Bean
    public SmartLifecycle clusterRedisMessagingLifecycle(
            ObjectProvider<RedisConnectionFactory> connectionFactoryProvider,
            ObjectProvider<SseEmitterManager> sseEmitterManagerProvider,
            ObjectProvider<ClusterCacheInvalidator> cacheInvalidatorProvider,
            @Value("${record-platform.sse.cluster.channel-prefix:sse:tenant:}") String sseChannelPrefix,
            @Value("${record-platform.cache.cluster-invalidation.channel:cache:evict}") String cacheEvictChannel) {
        return new SmartLifecycle() {
            private volatile boolean running = false;
            private volatile RedisMessageListenerContainer container;

            @Override
            public void start() {
                if (running) {
                    return;
                }
                RedisConnectionFactory connectionFactory = connectionFactoryProvider.getIfAvailable();
                if (connectionFactory == null) {
                    log.debug("RedisConnectionFactory absent; skipping cluster Pub/Sub subscriptions");
                    return;
                }
                RedisMessageListenerContainer listenerContainer = new RedisMessageListenerContainer();
                listenerContainer.setConnectionFactory(connectionFactory);

                MessageListener sseListener = (message, pattern) -> {
                    String payload = new String(message.getBody(), StandardCharsets.UTF_8);
                    sseEmitterManagerProvider.ifAvailable(manager -> manager.handleClusterMessage(payload));
                };
                MessageListener cacheListener = (message, pattern) -> {
                    String payload = new String(message.getBody(), StandardCharsets.UTF_8);
                    cacheInvalidatorProvider.ifAvailable(invalidator -> invalidator.handleInvalidationMessage(payload));
                };

                listenerContainer.addMessageListener(sseListener, new PatternTopic(sseChannelPrefix + "*"));
                listenerContainer.addMessageListener(cacheListener, new ChannelTopic(cacheEvictChannel));
                this.container = listenerContainer;
                try {
                    listenerContainer.afterPropertiesSet();
                    listenerContainer.start();
                } catch (RuntimeException e) {
                    try {
                        listenerContainer.destroy();
                    } catch (Exception destroyError) {
                        log.warn("Error destroying cluster RedisMessageListenerContainer: {}",
                                destroyError.getMessage());
                    } finally {
                        this.container = null;
                    }
                    throw e;
                }

                this.running = true;
                log.info("Cluster Redis Pub/Sub subscriptions started: ssePattern={}*, cacheChannel={}",
                        sseChannelPrefix, cacheEvictChannel);
            }

            @Override
            public void stop() {
                running = false;
                if (container != null) {
                    try {
                        container.stop();
                        container.destroy();
                    } catch (Exception e) {
                        log.warn("Error stopping cluster RedisMessageListenerContainer: {}", e.getMessage());
                    } finally {
                        container = null;
                    }
                }
            }

            @Override
            public boolean isRunning() {
                return running;
            }
        };
    }
}
