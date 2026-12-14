package cn.flying.service.auth;

import cn.flying.common.util.Const;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * Configuration properties governing short-lived access tokens, HttpOnly refresh cookies,
 * reversible rollout modes, and auth extension feature flags.
 */
@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "auth.session")
public class AuthSessionProperties {

    /**
     * Rollout mode for token refresh and cookie sessions.
     */
    public enum SessionMode {
        /** Accepts both HttpOnly refresh cookies and legacy Bearer refresh for zero-downtime rollout. */
        DUAL,
        /** Enforces HttpOnly refresh cookie rotation and disables legacy Bearer refresh. */
        COOKIE,
        /** Disables refresh cookies and keeps legacy Bearer refresh behavior. */
        LEGACY
    }

    /** Active session mode (defaults to DUAL for reversible gray rollout). */
    private SessionMode mode = SessionMode.DUAL;

    /** Access token TTL in minutes when issued under cookie-backed sessions. */
    private int accessTokenTtlMinutes = 15;

    /** Refresh token family TTL in days. */
    private int refreshTokenTtlDays = 7;

    /** Cookie name carrying the opaque refresh token. */
    private String cookieName = Const.DEFAULT_REFRESH_COOKIE_NAME;

    /** Optional explicit cookie path override; blank derives "<contextPath>/api/v1/auth". */
    private String cookiePath = "";

    /** SameSite attribute for the refresh cookie. */
    private String cookieSameSite = "Lax";

    /** Secure attribute for the refresh cookie (enable in HTTPS deployments). */
    private boolean cookieSecure = false;

    /** Feature gate for Passkey / WebAuthn extension providers. */
    private boolean passkeyEnabled = false;

    /** Feature gate for tenant OIDC federation providers. */
    private boolean oidcEnabled = false;

    /** Returns validated access token TTL duration. */
    public Duration accessTokenTtl() {
        return Duration.ofMinutes(Math.max(1, accessTokenTtlMinutes));
    }

    /** Returns validated refresh token TTL duration. */
    public Duration refreshTokenTtl() {
        return Duration.ofDays(Math.max(1, refreshTokenTtlDays));
    }

    /** Returns whether refresh cookie issuance and rotation are enabled. */
    public boolean isCookieEnabled() {
        return mode == SessionMode.DUAL || mode == SessionMode.COOKIE;
    }

    /** Returns whether legacy Bearer token refresh remains permitted. */
    public boolean isLegacyBearerRefreshAllowed() {
        return mode == SessionMode.DUAL || mode == SessionMode.LEGACY;
    }
}
