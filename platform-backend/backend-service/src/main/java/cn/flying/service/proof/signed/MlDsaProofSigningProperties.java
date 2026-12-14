package cn.flying.service.proof.signed;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Configuration properties for the experimental JDK 25 ML-DSA-65 (JEP 497) proof signing provider.
 */
@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "proof.signing.mldsa65")
public class MlDsaProofSigningProperties {

    private boolean enabled = false;

    private String keyId = "mldsa65-dev";

    private Integer keyVersion = 1;

    private String keyStatus = "DISABLED";

    private String privateKeyPkcs8;

    private String publicKeySpki;

    /**
     * Allows generating an in-memory ephemeral ML-DSA-65 key pair in non-production experimental runs
     * when static PKCS#8 / SPKI material is not configured.
     */
    private boolean ephemeralDevKeyEnabled = false;
}
