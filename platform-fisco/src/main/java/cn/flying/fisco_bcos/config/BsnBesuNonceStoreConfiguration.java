package cn.flying.fisco_bcos.config;

import cn.flying.fisco_bcos.adapter.impl.BsnBesuFileNonceStateStore;
import cn.flying.fisco_bcos.adapter.impl.BsnBesuNonceStateStore;
import cn.flying.fisco_bcos.adapter.impl.BsnBesuRedisNonceStateStore;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.web3j.crypto.Credentials;

/**
 * Configures the active {@link BsnBesuNonceStateStore} implementation when
 * {@code blockchain.active=bsn-besu}.
 */
@Configuration
@ConditionalOnProperty(name = "blockchain.active", havingValue = "bsn-besu")
public class BsnBesuNonceStoreConfiguration {

    /**
     * Validate the configured nonce store type early instead of letting Spring fail later with
     * a generic missing bean error.
     */
    @Bean
    public InitializingBean nonceStoreTypeValidator(BsnBesuConfig besuConfig) {
        return () -> validateStoreType(besuConfig.getNonce().getStoreType());
    }

    /**
     * Reject unsupported nonce store types while treating blank or omitted values as default {@code file}.
     */
    public static void validateStoreType(String storeType) {
        if (storeType == null || storeType.isBlank() || "file".equals(storeType) || "redis".equals(storeType)) {
            return;
        }
        throw new IllegalArgumentException(
                "Unsupported blockchain.bsn-besu.nonce.store-type='" + storeType + "'; expected 'file' or 'redis'"
        );
    }

    /**
     * Create the file-backed single-writer nonce store when {@code store-type=file} or omitted.
     */
    @Bean
    @ConditionalOnProperty(
            name = "blockchain.bsn-besu.nonce.store-type",
            havingValue = "file",
            matchIfMissing = true
    )
    public BsnBesuNonceStateStore fileNonceStateStore(
            BsnBesuConfig besuConfig,
            Credentials credentials
    ) {
        return new BsnBesuFileNonceStateStore(besuConfig, credentials);
    }

    /**
     * Create the Redis Lua lease + fencing token nonce store when {@code store-type=redis}.
     */
    @Bean
    @ConditionalOnProperty(
            name = "blockchain.bsn-besu.nonce.store-type",
            havingValue = "redis"
    )
    public BsnBesuNonceStateStore redisNonceStateStore(
            BsnBesuConfig besuConfig,
            Credentials credentials,
            StringRedisTemplate stringRedisTemplate
    ) {
        return new BsnBesuRedisNonceStateStore(besuConfig, credentials, stringRedisTemplate);
    }
}
