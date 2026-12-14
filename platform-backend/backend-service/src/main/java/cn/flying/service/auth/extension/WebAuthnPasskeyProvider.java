package cn.flying.service.auth.extension;

import java.time.Instant;
import java.util.Optional;

/**
 * Extension SPI for future Passkey / WebAuthn credential registration and assertion verification.
 */
public interface WebAuthnPasskeyProvider {

    /** Returns the provider identifier (e.g., "webauthn4j", "noop"). */
    String providerName();

    /** Returns whether this provider is active and ready to serve ceremonies. */
    boolean isEnabled();

    /**
     * Generates a WebAuthn registration challenge for an authenticated user.
     *
     * @param tenantId tenant identifier
     * @param userId account identifier
     * @param username canonical account username
     * @return registration challenge payload when enabled
     */
    Optional<PasskeyChallenge> beginRegistration(Long tenantId, Long userId, String username);

    /**
     * Verifies a WebAuthn attestation response and binds the credential to the account.
     *
     * @param tenantId tenant identifier
     * @param userId account identifier
     * @param challengeId issued challenge identifier
     * @param clientResponseJson serialized authenticator response JSON
     * @return verification outcome
     */
    PasskeyVerificationResult completeRegistration(
            Long tenantId,
            Long userId,
            String challengeId,
            String clientResponseJson);

    /**
     * Generates a WebAuthn authentication assertion challenge.
     *
     * @param tenantId tenant identifier
     * @param usernameHint optional username or email hint
     * @return assertion challenge payload when enabled
     */
    Optional<PasskeyChallenge> beginAssertion(Long tenantId, String usernameHint);

    /**
     * Verifies a WebAuthn authentication assertion response.
     *
     * @param tenantId tenant identifier
     * @param challengeId issued challenge identifier
     * @param clientResponseJson serialized authenticator assertion JSON
     * @return verification outcome containing resolved user identity on success
     */
    PasskeyVerificationResult completeAssertion(
            Long tenantId,
            String challengeId,
            String clientResponseJson);

    /** Challenge payload handed to browser WebAuthn APIs. */
    record PasskeyChallenge(String challengeId, String challengeBase64Url, String rpId, Instant expiresAt) {
    }

    /** Verification result returned by a Passkey provider. */
    record PasskeyVerificationResult(boolean verified, Long userId, String credentialId, String failureReason) {

        /** Factory for a rejected or unsupported verification attempt. */
        public static PasskeyVerificationResult rejected(String reason) {
            return new PasskeyVerificationResult(false, null, null, reason);
        }
    }
}
