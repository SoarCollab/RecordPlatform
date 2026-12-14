package cn.flying.service.auth;

import cn.flying.common.constant.UserRole;
import cn.flying.common.util.Const;
import cn.flying.dao.dto.Account;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * Manages Redis-backed opaque refresh token families with atomic rotation and reuse revocation.
 *
 * <p>Only SHA-256 digests of opaque refresh tokens are stored in Redis. Replaying an already
 * rotated refresh token immediately revokes the entire token family to contain token theft.
 */
@Slf4j
@Service
public class RefreshTokenSessionService {

    private static final int TOKEN_ENTROPY_BYTES = 32;
    private static final String STATUS_ACTIVE = "ACTIVE";
    private static final String AUTH_COOKIE_SUFFIX = "/api/v1/auth";

    private static final String ROTATE_LUA = """
            local oldKey = KEYS[1]
            local newKey = KEYS[2]
            local ttlSeconds = tonumber(ARGV[1])
            local newHash = ARGV[2]
            local expectedTenant = ARGV[3]
            local familyPrefix = ARGV[4]
            local revokedPrefix = ARGV[5]
            local tokenPrefix = ARGV[6]

            local raw = redis.call('GET', oldKey)
            if not raw then
                return {'INVALID'}
            end

            local parts = {}
            local start = 1
            while true do
                local sep = string.find(raw, '|', start, true)
                if not sep then
                    table.insert(parts, string.sub(raw, start))
                    break
                end
                table.insert(parts, string.sub(raw, start, sep - 1))
                start = sep + 1
            end

            if #parts ~= 8 then
                return {'INVALID'}
            end

            local status = parts[1]
            local familyId = parts[2]
            local userId = parts[3]
            local tenantId = parts[4]
            local username = parts[5]
            local role = parts[6]
            local scope = parts[7]
            local authVersion = parts[8]

            if expectedTenant ~= '' and tenantId ~= expectedTenant then
                return {'TENANT_MISMATCH', familyId, userId}
            end

            local familyKey = familyPrefix .. familyId
            local revokedKey = revokedPrefix .. familyId

            if redis.call('EXISTS', revokedKey) == 1 then
                return {'REUSE_DETECTED', familyId, userId}
            end

            local payloadTail = familyId .. '|' .. userId .. '|' .. tenantId .. '|' .. username
                    .. '|' .. role .. '|' .. scope .. '|' .. authVersion

            if status == 'ACTIVE' then
                local remainingTtl = redis.call('TTL', oldKey)
                if remainingTtl < 60 then
                    remainingTtl = ttlSeconds
                end
                redis.call('SET', oldKey, 'ROTATED|' .. payloadTail, 'EX', remainingTtl)
                redis.call('SET', newKey, 'ACTIVE|' .. payloadTail, 'EX', ttlSeconds)
                redis.call('SADD', familyKey, newHash)
                redis.call('EXPIRE', familyKey, ttlSeconds)
                return {'ROTATED', familyId, userId, tenantId, username, role, scope, authVersion}
            end

            -- Token was already rotated or revoked: revoke the entire family immediately.
            redis.call('SET', revokedKey, '1', 'EX', ttlSeconds)
            local members = redis.call('SMEMBERS', familyKey)
            for _, memberHash in ipairs(members) do
                redis.call('DEL', tokenPrefix .. memberHash)
            end
            redis.call('DEL', familyKey)
            return {'REUSE_DETECTED', familyId, userId}
            """;

    private static final DefaultRedisScript<List> ROTATE_SCRIPT = createRotateScript();

    private final StringRedisTemplate redisTemplate;
    private final AuthSessionProperties properties;
    private final MeterRegistry meterRegistry;
    private final SecureRandom secureRandom = new SecureRandom();

    /**
     * Creates the refresh token session service.
     *
     * @param redisTemplate Redis template for atomic rotation and family tracking
     * @param properties session configuration properties
     * @param meterRegistryProvider optional Micrometer registry for rotation/reuse counters
     */
    public RefreshTokenSessionService(
            StringRedisTemplate redisTemplate,
            AuthSessionProperties properties,
            ObjectProvider<MeterRegistry> meterRegistryProvider) {
        this.redisTemplate = redisTemplate;
        this.properties = properties;
        this.meterRegistry = meterRegistryProvider != null ? meterRegistryProvider.getIfAvailable() : null;
    }

    /** Returns whether HttpOnly refresh cookie sessions are enabled in the current mode. */
    public boolean isCookieSessionEnabled() {
        return properties.isCookieEnabled();
    }

    /** Returns whether legacy Bearer refresh remains allowed in the current mode. */
    public boolean isLegacyBearerRefreshAllowed() {
        return properties.isLegacyBearerRefreshAllowed();
    }

    /** Returns the configured short-lived access token lifetime. */
    public Duration accessTokenTtl() {
        return properties.accessTokenTtl();
    }

    /** Returns the active rollout mode. */
    public AuthSessionProperties.SessionMode sessionMode() {
        return properties.getMode();
    }

    /**
     * Issues a new refresh token family upon successful authentication.
     *
     * @param account authenticated account entity
     * @param contextPath servlet context path used to scope the refresh cookie path
     * @return issued session metadata and HttpOnly Set-Cookie directive
     */
    public IssuedRefreshSession issueFamily(Account account, String contextPath) {
        if (account == null || account.getId() == null || account.getTenantId() == null
                || !StringUtils.hasText(account.getUsername()) || !StringUtils.hasText(account.getRole())
                || account.getAuthVersion() == null) {
            throw new IllegalArgumentException("Incomplete account identity for refresh session");
        }
        String sanitizedUsername = account.getUsername().replace("|", "");
        String scope = UserRole.getRole(account.getRole()).scope();
        if (scope == null) {
            throw new IllegalArgumentException("Unsupported role for refresh session");
        }

        String familyId = UUID.randomUUID().toString().replace("-", "");
        String rawToken = generateOpaqueToken();
        String tokenHash = sha256Hex(rawToken);
        long ttlSeconds = properties.refreshTokenTtl().toSeconds();

        String payload = String.join("|",
                STATUS_ACTIVE,
                familyId,
                String.valueOf(account.getId()),
                String.valueOf(account.getTenantId()),
                sanitizedUsername,
                account.getRole(),
                scope,
                String.valueOf(account.getAuthVersion()));

        String tokenKey = tokenKey(tokenHash);
        String familyKey = familyKey(familyId);
        redisTemplate.opsForValue().set(tokenKey, payload, ttlSeconds, TimeUnit.SECONDS);
        redisTemplate.opsForSet().add(familyKey, tokenHash);
        redisTemplate.expire(familyKey, ttlSeconds, TimeUnit.SECONDS);

        ResponseCookie cookie = buildRefreshCookie(rawToken, contextPath);
        return new IssuedRefreshSession(familyId, rawToken, cookie);
    }

    /**
     * Atomically rotates a refresh token or revokes its entire family if reuse is detected.
     *
     * @param rawRefreshToken opaque refresh token extracted from the HttpOnly cookie
     * @param expectedTenantId optional tenant id from request context to prevent cross-tenant replay
     * @param contextPath servlet context path for building the rotated Set-Cookie header
     * @return rotation outcome containing either the rotated session or a failure reason
     */
    @SuppressWarnings("unchecked")
    public RotationResult rotate(String rawRefreshToken, Long expectedTenantId, String contextPath) {
        if (!StringUtils.hasText(rawRefreshToken)) {
            return RotationResult.invalid();
        }
        String oldHash = sha256Hex(rawRefreshToken);
        String newRawToken = generateOpaqueToken();
        String newHash = sha256Hex(newRawToken);
        long ttlSeconds = properties.refreshTokenTtl().toSeconds();

        List<Object> result = redisTemplate.execute(
                ROTATE_SCRIPT,
                List.of(tokenKey(oldHash), tokenKey(newHash)),
                String.valueOf(ttlSeconds),
                newHash,
                expectedTenantId != null ? String.valueOf(expectedTenantId) : "",
                Const.REFRESH_FAMILY_PREFIX,
                Const.REFRESH_FAMILY_REVOKED_PREFIX,
                Const.REFRESH_TOKEN_PREFIX);

        if (result == null || result.isEmpty()) {
            return RotationResult.invalid();
        }

        String outcome = String.valueOf(result.getFirst());
        if ("ROTATED".equals(outcome) && result.size() == 8) {
            try {
                String familyId = String.valueOf(result.get(1));
                Long userId = Long.valueOf(String.valueOf(result.get(2)));
                Long tenantId = Long.valueOf(String.valueOf(result.get(3)));
                String username = String.valueOf(result.get(4));
                String role = String.valueOf(result.get(5));
                String scope = String.valueOf(result.get(6));
                Long authVersion = Long.valueOf(String.valueOf(result.get(7)));
                incrementMetric("app.auth.refresh.rotated");
                ResponseCookie rotatedCookie = buildRefreshCookie(newRawToken, contextPath);
                return new RotationResult(
                        RotationStatus.ROTATED,
                        familyId,
                        userId,
                        tenantId,
                        username,
                        role,
                        scope,
                        authVersion,
                        newRawToken,
                        rotatedCookie);
            } catch (NumberFormatException exception) {
                log.warn("Malformed numeric field in refresh rotation payload; rejecting token");
                return RotationResult.invalid();
            }
        }

        if ("REUSE_DETECTED".equals(outcome)) {
            incrementMetric("app.auth.refresh.reuse_detected");
            String familyId = result.size() > 1 ? String.valueOf(result.get(1)) : "unknown";
            String userId = result.size() > 2 ? String.valueOf(result.get(2)) : "unknown";
            log.warn("Refresh token reuse detected; revoked entire session family: familyId={}, userId={}",
                    familyId, userId);
            return RotationResult.reuseDetected(familyId);
        }

        if ("TENANT_MISMATCH".equals(outcome)) {
            String familyId = result.size() > 1 ? String.valueOf(result.get(1)) : "unknown";
            log.warn("Refresh token tenant mismatch rejected: familyId={}, expectedTenantId={}",
                    familyId, expectedTenantId);
            return RotationResult.tenantMismatch(familyId);
        }

        return RotationResult.invalid();
    }

    /**
     * Revokes the refresh token family associated with the supplied opaque refresh token.
     *
     * @param rawRefreshToken opaque refresh token from cookie
     * @return true when a family was located and revoked
     */
    public boolean revokeByRawToken(String rawRefreshToken) {
        if (!StringUtils.hasText(rawRefreshToken)) {
            return false;
        }
        String tokenHash = sha256Hex(rawRefreshToken);
        String raw = redisTemplate.opsForValue().get(tokenKey(tokenHash));
        if (!StringUtils.hasText(raw)) {
            return false;
        }
        String[] parts = raw.split("\\|", -1);
        if (parts.length != 8) {
            redisTemplate.delete(tokenKey(tokenHash));
            return false;
        }
        revokeFamily(parts[1]);
        return true;
    }

    /**
     * Marks a token family as revoked and deletes all member refresh token entries in Redis.
     *
     * @param familyId refresh token family identifier
     */
    public void revokeFamily(String familyId) {
        if (!StringUtils.hasText(familyId)) {
            return;
        }
        long ttlSeconds = properties.refreshTokenTtl().toSeconds();
        String familyKey = familyKey(familyId);
        redisTemplate.opsForValue().set(revokedFamilyKey(familyId), "1", ttlSeconds, TimeUnit.SECONDS);
        Set<String> memberHashes = redisTemplate.opsForSet().members(familyKey);
        if (memberHashes != null && !memberHashes.isEmpty()) {
            List<String> keys = memberHashes.stream().map(this::tokenKey).toList();
            redisTemplate.delete(keys);
        }
        redisTemplate.delete(familyKey);
    }

    /** Returns the configured refresh cookie name. */
    public String cookieName() {
        return properties.getCookieName();
    }

    /**
     * Parses a raw Cookie header string and extracts the configured refresh cookie value.
     *
     * @param cookieHeader raw HTTP Cookie header
     * @return raw refresh token or null when absent
     */
    public String extractRefreshCookieHeader(String cookieHeader) {
        if (!StringUtils.hasText(cookieHeader)) {
            return null;
        }
        String target = properties.getCookieName();
        for (String pair : cookieHeader.split(";")) {
            int eq = pair.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            String name = pair.substring(0, eq).trim();
            if (target.equals(name)) {
                String value = pair.substring(eq + 1).trim();
                return StringUtils.hasText(value) ? value : null;
            }
        }
        return null;
    }

    /**
     * Builds the HttpOnly refresh token cookie scoped to auth endpoints.
     *
     * @param rawToken opaque refresh token value
     * @param contextPath servlet context path
     * @return formatted Set-Cookie directive
     */
    public ResponseCookie buildRefreshCookie(String rawToken, String contextPath) {
        return ResponseCookie.from(properties.getCookieName(), rawToken)
                .httpOnly(true)
                .secure(properties.isCookieSecure())
                .sameSite(properties.getCookieSameSite())
                .path(resolveCookiePath(contextPath))
                .maxAge(properties.refreshTokenTtl())
                .build();
    }

    /**
     * Builds an expiring Set-Cookie header to clear the browser refresh cookie.
     *
     * @param contextPath servlet context path
     * @return clearing Set-Cookie directive
     */
    public ResponseCookie buildClearCookie(String contextPath) {
        return ResponseCookie.from(properties.getCookieName(), "")
                .httpOnly(true)
                .secure(properties.isCookieSecure())
                .sameSite(properties.getCookieSameSite())
                .path(resolveCookiePath(contextPath))
                .maxAge(Duration.ZERO)
                .build();
    }

    private String resolveCookiePath(String contextPath) {
        if (StringUtils.hasText(properties.getCookiePath())) {
            return properties.getCookiePath().trim();
        }
        if (StringUtils.hasText(contextPath) && !"/".equals(contextPath.trim())) {
            String normalized = contextPath.trim();
            if (normalized.endsWith("/")) {
                normalized = normalized.substring(0, normalized.length() - 1);
            }
            return normalized + AUTH_COOKIE_SUFFIX;
        }
        return AUTH_COOKIE_SUFFIX;
    }

    private String generateOpaqueToken() {
        byte[] bytes = new byte[TOKEN_ENTROPY_BYTES];
        secureRandom.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    static String sha256Hex(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 unavailable in JVM", exception);
        }
    }

    private String tokenKey(String tokenHash) {
        return Const.REFRESH_TOKEN_PREFIX + tokenHash;
    }

    private String familyKey(String familyId) {
        return Const.REFRESH_FAMILY_PREFIX + familyId;
    }

    private String revokedFamilyKey(String familyId) {
        return Const.REFRESH_FAMILY_REVOKED_PREFIX + familyId;
    }

    private void incrementMetric(String metricName) {
        if (meterRegistry != null) {
            Counter.builder(metricName).register(meterRegistry).increment();
        }
    }

    private static DefaultRedisScript<List> createRotateScript() {
        DefaultRedisScript<List> script = new DefaultRedisScript<>();
        script.setScriptText(ROTATE_LUA);
        script.setResultType(List.class);
        return script;
    }

    /** Result status of a refresh token rotation attempt. */
    public enum RotationStatus {
        ROTATED,
        REUSE_DETECTED,
        TENANT_MISMATCH,
        INVALID
    }

    /** Newly issued refresh family session and Set-Cookie payload. */
    public record IssuedRefreshSession(String familyId, String rawToken, ResponseCookie cookie) {
    }

    /** Outcome of an atomic refresh token rotation. */
    public record RotationResult(
            RotationStatus status,
            String familyId,
            Long userId,
            Long tenantId,
            String username,
            String role,
            String scope,
            Long authVersion,
            String rawToken,
            ResponseCookie cookie) {

        /** Convenience factory for missing/invalid tokens. */
        public static RotationResult invalid() {
            return new RotationResult(RotationStatus.INVALID, null, null, null, null, null, null, null, null, null);
        }

        /** Convenience factory when a rotated token is replayed and the family is revoked. */
        public static RotationResult reuseDetected(String familyId) {
            return new RotationResult(
                    RotationStatus.REUSE_DETECTED, familyId, null, null, null, null, null, null, null, null);
        }

        /** Convenience factory when request tenant header disagrees with refresh token tenant. */
        public static RotationResult tenantMismatch(String familyId) {
            return new RotationResult(
                    RotationStatus.TENANT_MISMATCH, familyId, null, null, null, null, null, null, null, null);
        }

        /** Returns true when rotation succeeded and produced a fresh token. */
        public boolean isRotated() {
            return status == RotationStatus.ROTATED;
        }
    }
}
