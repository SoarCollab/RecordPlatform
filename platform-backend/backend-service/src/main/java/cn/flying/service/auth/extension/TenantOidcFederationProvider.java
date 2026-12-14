package cn.flying.service.auth.extension;

import java.util.List;
import java.util.Optional;

/**
 * Extension SPI for tenant-scoped OpenID Connect (OIDC) federation providers.
 */
public interface TenantOidcFederationProvider {

    /** Returns whether OIDC federation is enabled in this provider implementation. */
    boolean isEnabled();

    /**
     * Lists public OIDC identity providers configured for the specified tenant.
     *
     * @param tenantId tenant identifier
     * @return configured OIDC providers (empty when none configured)
     */
    List<OidcProviderDescriptor> listProviders(Long tenantId);

    /**
     * Builds a PKCE-capable OIDC authorization redirect URL.
     *
     * @param tenantId tenant identifier
     * @param providerId configured provider identifier
     * @param redirectUri callback redirect URI
     * @param state CSRF state token
     * @return authorization URL when the provider exists and is enabled
     */
    Optional<String> buildAuthorizationUrl(Long tenantId, String providerId, String redirectUri, String state);

    /**
     * Exchanges an OIDC authorization code for a verified external identity subject.
     *
     * @param tenantId tenant identifier
     * @param providerId configured provider identifier
     * @param authorizationCode callback code
     * @param redirectUri callback redirect URI
     * @return verified OIDC identity claims on success
     */
    Optional<OidcIdentityResult> exchangeCode(
            Long tenantId,
            String providerId,
            String authorizationCode,
            String redirectUri);

    /** Public descriptor for an OIDC provider surfaced in capability discovery. */
    record OidcProviderDescriptor(String providerId, String displayName, String authorizationEndpoint) {
    }

    /** Verified external identity returned after OIDC token/ID-token validation. */
    record OidcIdentityResult(String providerId, String subject, String email, String displayName, boolean emailVerified) {
    }
}
