package cn.flying.service.key;

import cn.flying.common.constant.ResultEnum;
import cn.flying.common.exception.GeneralException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import javax.crypto.Cipher;
import javax.crypto.KEM;
import javax.crypto.Mac;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.Objects;

/**
 * Experimental hybrid key encapsulation provider powered by JDK 25 native ML-KEM-768 (JEP 496 / FIPS 203),
 * HKDF-SHA-256 key derivation, and AES-256-GCM authenticated DEK wrapping.
 * <p>
 * All encapsulate/decapsulate calls pass through {@link CryptoSuiteRegistry} so production deployments remain
 * fail-closed until ML-KEM-768 graduates out of {@link CryptoSuiteStatus#EXPERIMENTAL}.
 */
@Service
@RequiredArgsConstructor
public class LocalMlKem768KeyEncapsulationService {

    public static final String JCA_KEM_ALGORITHM = "ML-KEM";
    public static final String JCA_KEYPAIR_ALGORITHM = "ML-KEM-768";
    private static final String AES_GCM_TRANSFORMATION = "AES/GCM/NoPadding";
    private static final String HMAC_SHA256 = "HmacSHA256";
    private static final byte[] HKDF_INFO_PREFIX =
            "record-platform/ml-kem-768/hybrid-wrap/v1".getBytes(StandardCharsets.UTF_8);
    private static final int AES_KEY_BYTES = 32;
    private static final int GCM_IV_BYTES = 12;
    private static final int GCM_TAG_BITS = 128;

    private final CryptoSuiteRegistry suiteRegistry;
    private final SecureRandom secureRandom = new SecureRandom();

    /**
     * Generates a fresh JDK 25 ML-KEM-768 key pair.
     */
    public KeyPair generateKeyPair() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance(JCA_KEYPAIR_ALGORITHM);
            return generator.generateKeyPair();
        } catch (Exception e) {
            throw new GeneralException(ResultEnum.FAIL, "生成 ML-KEM-768 密钥对失败");
        }
    }

    /**
     * Encapsulates a fresh shared secret with ML-KEM-768 and wraps {@code plaintextDek} using AES-256-GCM.
     */
    public HybridKemWrappedKey encapsulateAndWrap(
            byte[] plaintextDek,
            byte[] aad,
            PublicKey recipientPublicKey,
            String keyId
    ) {
        suiteRegistry.requireForWrite(
                CryptoSuiteType.KEM,
                CryptoSuiteIds.ML_KEM_768_DRAFT,
                CryptoSuiteIds.LOCAL_ML_KEM_768_PROVIDER,
                CryptoSuiteIds.PROVIDER_CONTRACT_V1);

        if (plaintextDek == null || plaintextDek.length == 0
                || recipientPublicKey == null
                || !StringUtils.hasText(keyId)) {
            throw new GeneralException(ResultEnum.PARAM_IS_INVALID, "ML-KEM-768 封装参数无效");
        }

        byte[] sharedSecretBytes = null;
        byte[] kekBytes = null;
        try {
            KEM kem = KEM.getInstance(JCA_KEM_ALGORITHM);
            KEM.Encapsulated encapsulated = kem.newEncapsulator(recipientPublicKey, secureRandom).encapsulate();
            byte[] kemCiphertext = encapsulated.encapsulation();
            SecretKey sharedSecret = encapsulated.key();
            sharedSecretBytes = sharedSecret.getEncoded();
            kekBytes = deriveAesKek(sharedSecretBytes, kemCiphertext, aad);

            byte[] iv = new byte[GCM_IV_BYTES];
            secureRandom.nextBytes(iv);
            Cipher cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION);
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(kekBytes, "AES"), new GCMParameterSpec(GCM_TAG_BITS, iv));
            if (aad != null && aad.length > 0) {
                cipher.updateAAD(aad);
            }
            byte[] wrappedCiphertext = cipher.doFinal(plaintextDek);

            return new HybridKemWrappedKey(
                    CryptoSuiteIds.ML_KEM_768_DRAFT,
                    CryptoSuiteIds.LOCAL_ML_KEM_768_PROVIDER,
                    CryptoSuiteIds.PROVIDER_CONTRACT_V1,
                    keyId,
                    Base64.getEncoder().encodeToString(kemCiphertext),
                    Base64.getEncoder().encodeToString(iv),
                    Base64.getEncoder().encodeToString(wrappedCiphertext));
        } catch (GeneralException e) {
            throw e;
        } catch (Exception e) {
            throw new GeneralException(ResultEnum.FAIL, "ML-KEM-768 混合密钥封装失败");
        } finally {
            zeroize(sharedSecretBytes);
            zeroize(kekBytes);
        }
    }

    /**
     * Decapsulates the ML-KEM-768 shared secret and authenticates/unwraps the wrapped DEK.
     */
    public byte[] decapsulateAndUnwrap(
            HybridKemWrappedKey wrapped,
            byte[] aad,
            PrivateKey recipientPrivateKey
    ) {
        if (wrapped == null || recipientPrivateKey == null) {
            throw new GeneralException(ResultEnum.PARAM_IS_INVALID, "ML-KEM-768 解封参数无效");
        }
        suiteRegistry.requireForRead(
                CryptoSuiteType.KEM,
                wrapped.suiteId(),
                wrapped.providerId(),
                wrapped.providerContractVersion());
        if (!Objects.equals(CryptoSuiteIds.ML_KEM_768_DRAFT, wrapped.suiteId())
                || !StringUtils.hasText(wrapped.kemEncapsulationBase64())
                || !StringUtils.hasText(wrapped.ivBase64())
                || !StringUtils.hasText(wrapped.ciphertextBase64())) {
            throw new GeneralException(ResultEnum.FILE_RECORD_ERROR, "ML-KEM-768 密文信封格式无效");
        }

        byte[] sharedSecretBytes = null;
        byte[] kekBytes = null;
        try {
            byte[] kemCiphertext = Base64.getDecoder().decode(wrapped.kemEncapsulationBase64());
            byte[] iv = Base64.getDecoder().decode(wrapped.ivBase64());
            byte[] wrappedCiphertext = Base64.getDecoder().decode(wrapped.ciphertextBase64());
            if (iv.length != GCM_IV_BYTES) {
                throw new GeneralException(ResultEnum.FILE_RECORD_ERROR, "ML-KEM-768 IV 长度无效");
            }

            KEM kem = KEM.getInstance(JCA_KEM_ALGORITHM);
            SecretKey sharedSecret = kem.newDecapsulator(recipientPrivateKey).decapsulate(kemCiphertext);
            sharedSecretBytes = sharedSecret.getEncoded();
            kekBytes = deriveAesKek(sharedSecretBytes, kemCiphertext, aad);

            Cipher cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION);
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(kekBytes, "AES"), new GCMParameterSpec(GCM_TAG_BITS, iv));
            if (aad != null && aad.length > 0) {
                cipher.updateAAD(aad);
            }
            return cipher.doFinal(wrappedCiphertext);
        } catch (GeneralException e) {
            throw e;
        } catch (Exception e) {
            throw new GeneralException(ResultEnum.FILE_RECORD_ERROR, "ML-KEM-768 混合密钥解封失败");
        } finally {
            zeroize(sharedSecretBytes);
            zeroize(kekBytes);
        }
    }

    /**
     * Single-block HKDF-SHA-256 (RFC 5869) derivation producing a 32-byte AES-256 KEK bound to the KEM ciphertext and AAD.
     */
    private byte[] deriveAesKek(byte[] ikm, byte[] salt, byte[] aad) throws Exception {
        Mac extractMac = Mac.getInstance(HMAC_SHA256);
        extractMac.init(new SecretKeySpec(salt, HMAC_SHA256));
        byte[] prk = extractMac.doFinal(ikm);
        try {
            Mac expandMac = Mac.getInstance(HMAC_SHA256);
            expandMac.init(new SecretKeySpec(prk, HMAC_SHA256));
            expandMac.update(HKDF_INFO_PREFIX);
            if (aad != null && aad.length > 0) {
                expandMac.update(aad);
            }
            expandMac.update((byte) 0x01);
            byte[] okm = expandMac.doFinal();
            return Arrays.copyOf(okm, AES_KEY_BYTES);
        } finally {
            zeroize(prk);
        }
    }

    private static void zeroize(byte[] bytes) {
        if (bytes != null) {
            Arrays.fill(bytes, (byte) 0);
        }
    }
}
