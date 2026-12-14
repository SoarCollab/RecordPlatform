package cn.flying.service.auth.extension;

import cn.flying.dao.vo.auth.AuthCapabilitiesVO;
import cn.flying.service.auth.AuthSessionProperties;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * Aggregates session rollout state with optional Passkey and tenant OIDC extension providers.
 */
@Service
public class AuthExtensionRegistry {

    private final AuthSessionProperties sessionProperties;
    private final WebAuthnPasskeyProvider passkeyProvider;
    private final TenantOidcFederationProvider oidcFederationProvider;

    /**
     * Creates the extension registry with optional SPI implementations.
     *
     * @param sessionProperties session configuration properties
     * @param passkeyProvider optional WebAuthn passkey provider bean
     * @param oidcFederationProvider optional tenant OIDC federation provider bean
     */
    public AuthExtensionRegistry(
            AuthSessionProperties sessionProperties,
            ObjectProvider<WebAuthnPasskeyProvider> passkeyProvider,
            ObjectProvider<TenantOidcFederationProvider> oidcFederationProvider) {
        this.sessionProperties = sessionProperties;
        this.passkeyProvider = passkeyProvider != null ? passkeyProvider.getIfAvailable() : null;
        this.oidcFederationProvider = oidcFederationProvider != null ? oidcFederationProvider.getIfAvailable() : null;
    }

    /**
     * Resolves public authentication capabilities for the requesting tenant.
     *
     * @param tenantId active tenant identifier
     * @return authentication capability view object
     */
    public AuthCapabilitiesVO describeCapabilities(Long tenantId) {
        boolean passkeyActive = sessionProperties.isPasskeyEnabled()
                && passkeyProvider != null
                && passkeyProvider.isEnabled();
        boolean oidcActive = sessionProperties.isOidcEnabled()
                && oidcFederationProvider != null
                && oidcFederationProvider.isEnabled();
        List<TenantOidcFederationProvider.OidcProviderDescriptor> descriptors = oidcActive
                ? oidcFederationProvider.listProviders(tenantId)
                : null;
        List<AuthCapabilitiesVO.OidcProviderSummary> oidcProviders = descriptors != null
                ? descriptors.stream()
                .map(descriptor -> new AuthCapabilitiesVO.OidcProviderSummary(
                        descriptor.providerId(),
                        descriptor.displayName(),
                        descriptor.authorizationEndpoint()))
                .toList()
                : List.of();
        return new AuthCapabilitiesVO(
                sessionProperties.getMode().name(),
                sessionProperties.isCookieEnabled(),
                passkeyActive,
                oidcActive,
                oidcProviders);
    }
}
