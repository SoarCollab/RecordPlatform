package cn.flying.service.auth;

import cn.flying.common.util.Const;
import cn.flying.dao.dto.Account;
import cn.flying.dao.vo.auth.AuthCapabilitiesVO;
import cn.flying.service.auth.extension.AuthExtensionRegistry;
import cn.flying.service.auth.extension.TenantOidcFederationProvider;
import cn.flying.service.auth.extension.WebAuthnPasskeyProvider;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.SetOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.ResponseCookie;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Unit tests for RefreshTokenSessionService, AuthSessionProperties, and AuthExtensionRegistry.
 */
@ExtendWith(MockitoExtension.class)
class RefreshTokenSessionServiceTest {

    @Mock
    private StringRedisTemplate redisTemplate;

    @Mock
    private ValueOperations<String, String> valueOperations;

    @Mock
    private SetOperations<String, String> setOperations;

    private AuthSessionProperties properties;
    private SimpleMeterRegistry meterRegistry;
    private RefreshTokenSessionService service;

    @BeforeEach
    void setUp() {
        properties = new AuthSessionProperties();
        properties.setMode(AuthSessionProperties.SessionMode.DUAL);
        properties.setAccessTokenTtlMinutes(15);
        properties.setRefreshTokenTtlDays(7);
        properties.setCookieSecure(true);
        properties.setCookieSameSite("Lax");
        meterRegistry = new SimpleMeterRegistry();

        @SuppressWarnings("unchecked")
        ObjectProvider<io.micrometer.core.instrument.MeterRegistry> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(meterRegistry);
        service = new RefreshTokenSessionService(redisTemplate, properties, provider);
    }

    @Test
    void issueFamilyStoresHashedTokenAndBuildsScopedHttpOnlyCookie() {
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(redisTemplate.opsForSet()).thenReturn(setOperations);

        Account account = sampleAccount();
        RefreshTokenSessionService.IssuedRefreshSession issued = service.issueFamily(account, "/record-platform");

        assertThat(issued.familyId()).isNotBlank();
        assertThat(issued.rawToken()).isNotBlank();
        ResponseCookie cookie = issued.cookie();
        assertThat(cookie.getName()).isEqualTo(Const.DEFAULT_REFRESH_COOKIE_NAME);
        assertThat(cookie.isHttpOnly()).isTrue();
        assertThat(cookie.isSecure()).isTrue();
        assertThat(cookie.getSameSite()).isEqualTo("Lax");
        assertThat(cookie.getPath()).isEqualTo("/record-platform/api/v1/auth");

        String expectedHash = RefreshTokenSessionService.sha256Hex(issued.rawToken());
        verify(valueOperations).set(
                eq(Const.REFRESH_TOKEN_PREFIX + expectedHash),
                eq("ACTIVE|" + issued.familyId() + "|100|1|alice|user|tenant|2"),
                eq(7L * 24 * 3600),
                eq(TimeUnit.SECONDS));
        verify(setOperations).add(Const.REFRESH_FAMILY_PREFIX + issued.familyId(), expectedHash);
    }

    @Test
    void issueFamilyRejectsIncompleteAccount() {
        Account incomplete = new Account();
        incomplete.setId(1L);
        assertThatThrownBy(() -> service.issueFamily(incomplete, ""))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @SuppressWarnings("unchecked")
    void rotateReturnsNewTokenCookieAndIncrementsMetric() {
        when(redisTemplate.execute(any(RedisScript.class), anyList(), any(), any(), any(), any(), any(), any()))
                .thenReturn(List.of("ROTATED", "fam-1", "100", "1", "alice", "user", "tenant", "2"));

        RefreshTokenSessionService.RotationResult result = service.rotate("opaque-refresh-1", 1L, "");

        assertThat(result.isRotated()).isTrue();
        assertThat(result.familyId()).isEqualTo("fam-1");
        assertThat(result.userId()).isEqualTo(100L);
        assertThat(result.tenantId()).isEqualTo(1L);
        assertThat(result.username()).isEqualTo("alice");
        assertThat(result.role()).isEqualTo("user");
        assertThat(result.scope()).isEqualTo("tenant");
        assertThat(result.authVersion()).isEqualTo(2L);
        assertThat(result.cookie().getPath()).isEqualTo("/api/v1/auth");
        assertThat(meterRegistry.get("app.auth.refresh.rotated").counter().count()).isEqualTo(1.0);
    }

    @Test
    @SuppressWarnings("unchecked")
    void rotateFlagsReuseDetectedAndIncrementsSecurityCounter() {
        when(redisTemplate.execute(any(RedisScript.class), anyList(), any(), any(), any(), any(), any(), any()))
                .thenReturn(List.of("REUSE_DETECTED", "fam-9", "100"));

        RefreshTokenSessionService.RotationResult result = service.rotate("replayed-token", 1L, "");

        assertThat(result.status()).isEqualTo(RefreshTokenSessionService.RotationStatus.REUSE_DETECTED);
        assertThat(result.isRotated()).isFalse();
        assertThat(result.familyId()).isEqualTo("fam-9");
        assertThat(meterRegistry.get("app.auth.refresh.reuse_detected").counter().count()).isEqualTo(1.0);
    }

    @Test
    @SuppressWarnings("unchecked")
    void rotateRejectsCrossTenantReplay() {
        when(redisTemplate.execute(any(RedisScript.class), anyList(), any(), any(), any(), any(), any(), any()))
                .thenReturn(List.of("TENANT_MISMATCH", "fam-2", "100"));

        RefreshTokenSessionService.RotationResult result = service.rotate("token-from-t1", 2L, "");

        assertThat(result.status()).isEqualTo(RefreshTokenSessionService.RotationStatus.TENANT_MISMATCH);
        assertThat(result.isRotated()).isFalse();
    }

    @Test
    void revokeByRawTokenRevokesEntireFamily() {
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(redisTemplate.opsForSet()).thenReturn(setOperations);

        String rawToken = "logout-raw-token";
        String tokenHash = RefreshTokenSessionService.sha256Hex(rawToken);
        when(valueOperations.get(Const.REFRESH_TOKEN_PREFIX + tokenHash))
                .thenReturn("ACTIVE|fam-logout|100|1|alice|user|tenant|0");
        when(setOperations.members(Const.REFRESH_FAMILY_PREFIX + "fam-logout"))
                .thenReturn(Set.of(tokenHash, "other-hash"));

        boolean revoked = service.revokeByRawToken(rawToken);

        assertThat(revoked).isTrue();
        verify(valueOperations).set(
                eq(Const.REFRESH_FAMILY_REVOKED_PREFIX + "fam-logout"),
                eq("1"),
                anyLong(),
                eq(TimeUnit.SECONDS));
        verify(redisTemplate).delete(any(java.util.Collection.class));
        verify(redisTemplate).delete(Const.REFRESH_FAMILY_PREFIX + "fam-logout");
    }

    @Test
    void extractRefreshCookieAndClearCookieRespectConfiguration() {
        assertThat(service.extractRefreshCookieHeader("other=x; " + Const.DEFAULT_REFRESH_COOKIE_NAME + "=secret-val"))
                .isEqualTo("secret-val");
        assertThat(service.cookieName()).isEqualTo(Const.DEFAULT_REFRESH_COOKIE_NAME);
        ResponseCookie clear = service.buildClearCookie("/record-platform");
        assertThat(clear.getMaxAge().isZero()).isTrue();
        assertThat(clear.getPath()).isEqualTo("/record-platform/api/v1/auth");
    }

    @Test
    void rolloutModesToggleCookieAndLegacyRefreshAppropriately() {
        properties.setMode(AuthSessionProperties.SessionMode.DUAL);
        assertThat(service.isCookieSessionEnabled()).isTrue();
        assertThat(service.isLegacyBearerRefreshAllowed()).isTrue();

        properties.setMode(AuthSessionProperties.SessionMode.COOKIE);
        assertThat(service.isCookieSessionEnabled()).isTrue();
        assertThat(service.isLegacyBearerRefreshAllowed()).isFalse();

        properties.setMode(AuthSessionProperties.SessionMode.LEGACY);
        assertThat(service.isCookieSessionEnabled()).isFalse();
        assertThat(service.isLegacyBearerRefreshAllowed()).isTrue();
    }

    @Test
    @SuppressWarnings("unchecked")
    void authExtensionRegistryReportsDisabledByDefaultAndExposesEnabledSpiProviders() {
        AuthExtensionRegistry defaultRegistry = new AuthExtensionRegistry(properties, null, null);
        AuthCapabilitiesVO defaultCaps = defaultRegistry.describeCapabilities(1L);
        assertThat(defaultCaps.getSessionMode()).isEqualTo("DUAL");
        assertThat(defaultCaps.isRefreshCookieEnabled()).isTrue();
        assertThat(defaultCaps.isPasskeyEnabled()).isFalse();
        assertThat(defaultCaps.isOidcEnabled()).isFalse();
        assertThat(defaultCaps.getOidcProviders()).isEmpty();

        properties.setPasskeyEnabled(true);
        properties.setOidcEnabled(true);
        WebAuthnPasskeyProvider passkeyProvider = mock(WebAuthnPasskeyProvider.class);
        when(passkeyProvider.isEnabled()).thenReturn(true);
        TenantOidcFederationProvider oidcProvider = mock(TenantOidcFederationProvider.class);
        when(oidcProvider.isEnabled()).thenReturn(true);
        when(oidcProvider.listProviders(1L)).thenReturn(List.of(
                new TenantOidcFederationProvider.OidcProviderDescriptor(
                        "okta-corp", "Corporate SSO", "https://sso.example.com/authorize")));

        ObjectProvider<WebAuthnPasskeyProvider> passkeyBean = mock(ObjectProvider.class);
        when(passkeyBean.getIfAvailable()).thenReturn(passkeyProvider);
        ObjectProvider<TenantOidcFederationProvider> oidcBean = mock(ObjectProvider.class);
        when(oidcBean.getIfAvailable()).thenReturn(oidcProvider);

        AuthExtensionRegistry enabledRegistry = new AuthExtensionRegistry(properties, passkeyBean, oidcBean);
        AuthCapabilitiesVO enabledCaps = enabledRegistry.describeCapabilities(1L);
        assertThat(enabledCaps.isPasskeyEnabled()).isTrue();
        assertThat(enabledCaps.isOidcEnabled()).isTrue();
        assertThat(enabledCaps.getOidcProviders()).hasSize(1);
        assertThat(enabledCaps.getOidcProviders().getFirst().getProviderId()).isEqualTo("okta-corp");

        // Null SPI provider list degrades cleanly to empty list
        when(oidcProvider.listProviders(2L)).thenReturn(null);
        assertThat(enabledRegistry.describeCapabilities(2L).getOidcProviders()).isEmpty();
        assertThat(WebAuthnPasskeyProvider.PasskeyVerificationResult.rejected("disabled").verified()).isFalse();
        assertThat(Optional.empty()).isEmpty();
    }

    @Test
    @SuppressWarnings("unchecked")
    void coversInvalidInputsMalformedPayloadsAndCookiePathOverrides() {
        assertThat(service.rotate(" ", 1L, "").status()).isEqualTo(RefreshTokenSessionService.RotationStatus.INVALID);
        assertThat(service.revokeByRawToken(" ")).isFalse();
        service.revokeFamily(" ");

        when(redisTemplate.execute(any(RedisScript.class), anyList(), any(), any(), any(), any(), any(), any()))
                .thenReturn(null, List.of("INVALID"), List.of("ROTATED", "fam", "not-a-num", "1", "a", "user", "tenant", "0"));
        assertThat(service.rotate("tok1", 1L, "").status()).isEqualTo(RefreshTokenSessionService.RotationStatus.INVALID);
        assertThat(service.rotate("tok2", 1L, "").status()).isEqualTo(RefreshTokenSessionService.RotationStatus.INVALID);
        assertThat(service.rotate("tok3", 1L, "").status()).isEqualTo(RefreshTokenSessionService.RotationStatus.INVALID);

        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.get(anyString())).thenReturn(null, "malformed-without-pipes");
        assertThat(service.revokeByRawToken("missing-tok")).isFalse();
        assertThat(service.revokeByRawToken("bad-tok")).isFalse();

        assertThat(service.extractRefreshCookieHeader(null)).isNull();
        assertThat(service.extractRefreshCookieHeader("malformed; other=1; rp_refresh_token=   ")).isNull();
        assertThat(service.sessionMode()).isEqualTo(AuthSessionProperties.SessionMode.DUAL);

        // Trailing slash contextPath & explicit cookiePath override & minimum TTL clamping
        assertThat(service.buildClearCookie("/record-platform/").getPath()).isEqualTo("/record-platform/api/v1/auth");
        properties.setCookiePath("/custom/auth");
        assertThat(service.buildRefreshCookie("v", "/ignored").getPath()).isEqualTo("/custom/auth");
        properties.setAccessTokenTtlMinutes(0);
        properties.setRefreshTokenTtlDays(-1);
        assertThat(service.accessTokenTtl()).isEqualTo(java.time.Duration.ofMinutes(1));
        assertThat(properties.refreshTokenTtl()).isEqualTo(java.time.Duration.ofDays(1));
    }

    private Account sampleAccount() {
        Account account = new Account();
        account.setId(100L);
        account.setTenantId(1L);
        account.setUsername("alice");
        account.setRole("user");
        account.setAuthVersion(2L);
        return account;
    }
}
