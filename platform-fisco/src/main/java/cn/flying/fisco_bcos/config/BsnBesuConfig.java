package cn.flying.fisco_bcos.config;

import lombok.Data;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * BSN Hyperledger Besu 配置类
 * 用于连接 BSN 区块链服务网络托管的 Hyperledger Besu 节点
 *
 * <p>激活条件: {@code blockchain.active=bsn-besu}
 */
@Data
@Configuration
@ConditionalOnProperty(name = "blockchain.active", havingValue = "bsn-besu")
@ConfigurationProperties(prefix = "blockchain.bsn-besu")
public class BsnBesuConfig {

    /**
     * BSN Besu RPC 地址
     */
    private String rpcUrl;

    /**
     * 链 ID
     */
    private Long chainId;

    /**
     * 钱包配置
     */
    private Wallet wallet = new Wallet();

    /**
     * 合约地址配置
     */
    private ContractAddresses contracts = new ContractAddresses();

    /**
     * Gas 配置
     */
    private GasConfig gas = new GasConfig();

    /**
     * Nonce 协调与单 writer 状态配置
     */
    private NonceConfig nonce = new NonceConfig();

    @Data
    public static class Wallet {
        /**
         * 钱包类型: local (私钥配置) 或 kms (后续支持)
         */
        private String type = "local";

        /**
         * 签名私钥 (type=local 时使用)
         */
        private String privateKey;
    }

    @Data
    public static class ContractAddresses {
        /**
         * Storage 合约地址
         */
        private String storage;

        /**
         * Sharing 合约地址
         */
        private String sharing;
    }

    @Data
    public static class GasConfig {
        /**
         * Gas 价格 (单位: wei)
         */
        private Long gasPrice = 0L;

        /**
         * Gas 限制
         */
        private Long gasLimit = 4_500_000L;
    }

    @Data
    public static class NonceConfig {
        /**
         * Nonce 状态存储类型: file (默认单机文件锁) 或 redis (多副本分布式租约 + fencing token)
         */
        private String storeType = "file";

        /**
         * 持久 nonce 状态和 signer 独占锁目录 (storeType=file 时必填)
         */
        private String stateDirectory;

        /**
         * Redis nonce 状态 key 前缀 (storeType=redis 时生效)
         */
        private String keyPrefix = "fisco:bsn-besu:nonce";

        /**
         * Redis writer 租约 TTL 秒数 (storeType=redis 时生效)
         */
        private long leaseTtlSeconds = 30L;

        /**
         * Redis writer 租约续期间隔秒数 (必须小于 leaseTtlSeconds)
         */
        private long leaseRenewIntervalSeconds = 10L;

        /**
         * 启动获取 Redis writer 租约的最大等待秒数 (默认 0 为立即失败；K8s 滚动更新建议配置 >0)
         */
        private long leaseAcquireTimeoutSeconds = 0L;
    }
}
