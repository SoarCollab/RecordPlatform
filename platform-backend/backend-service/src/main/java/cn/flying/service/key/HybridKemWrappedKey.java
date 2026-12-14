package cn.flying.service.key;

/**
 * Persisted envelope artifact produced by the experimental ML-KEM-768 + AES-256-GCM hybrid encapsulation provider.
 */
public record HybridKemWrappedKey(
        String suiteId,
        String providerId,
        int providerContractVersion,
        String keyId,
        String kemEncapsulationBase64,
        String ivBase64,
        String ciphertextBase64
) {
}
