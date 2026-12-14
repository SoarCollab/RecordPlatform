package cn.flying.common.util;

import com.auth0.jwt.JWT;
import com.auth0.jwt.JWTVerifier;
import com.auth0.jwt.algorithms.Algorithm;
import com.auth0.jwt.exceptions.JWTVerificationException;
import com.auth0.jwt.interfaces.Claim;
import com.auth0.jwt.interfaces.DecodedJWT;
import cn.flying.common.constant.UserRole;
import cn.flying.common.constant.PlatformPermissions;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.util.StringUtils;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.Calendar;
import java.util.Date;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * 用于处理Jwt令牌的工具类
 */
@Slf4j
@Component
public class JwtUtils {

    //用于给Jwt令牌签名校验的秘钥
    @Value("${spring.security.jwt.key}")
    private String KEY;
    //令牌的过期时间，以小时为单位
    @Value("${spring.security.jwt.expire}")
    private int EXPIRE;
    //为用户生成Jwt令牌的冷却时间，防止刷接口频繁登录生成令牌，以秒为单位
    @Value("${spring.security.jwt.limit.base}")
    private int LIMIT_BASE;
    //用户如果继续恶意刷令牌，更严厉的封禁时间
    @Value("${spring.security.jwt.limit.upgrade}")
    private int LIMIT_UPGRADE;
    //判定用户在冷却时间内，继续恶意刷令牌的次数
    @Value("${spring.security.jwt.limit.frequency}")
    private int LIMIT_FREQUENCY;

    @Resource
    StringRedisTemplate template;

    @Resource
    FlowUtils utils;

    private static final int MIN_KEY_LENGTH = 32;
    private static final double MIN_ENTROPY_BITS = 128.0;
    private static final String ISSUER = "record-platform";
    private static final String AUDIENCE = "record-platform-api";

    private Algorithm algorithm;
    private JWTVerifier verifier;

    @PostConstruct
    void init() {
        validateKey();
        // 初始化算法和验证器（使用 HMAC512 更安全）
        this.algorithm = Algorithm.HMAC512(KEY);
        this.verifier = JWT.require(algorithm)
                .withIssuer(ISSUER)
                .withAudience(AUDIENCE)
                .build();
        log.info("JWT security initialized: issuer={}, audience={}", ISSUER, AUDIENCE);
    }

    /**
     * 验证 JWT 密钥强度
     */
    private void validateKey() {
        if (!StringUtils.hasText(KEY)) {
            throw new IllegalStateException(
                    "JWT key must be provided via JWT_KEY environment variable");
        }

        if (KEY.length() < MIN_KEY_LENGTH) {
            throw new IllegalStateException(
                    "JWT key must be at least " + MIN_KEY_LENGTH + " characters long, got " + KEY.length());
        }

        // 检查密钥熵值
        double entropy = calculateEntropy(KEY);
        if (entropy < MIN_ENTROPY_BITS) {
            log.warn("JWT key entropy ({} bits) is below recommended minimum ({} bits). " +
                    "Consider using a more random key.", String.format("%.2f", entropy), MIN_ENTROPY_BITS);
        }

        // 检查是否为常见弱密钥
        if (isWeakKey(KEY)) {
            throw new IllegalStateException(
                    "JWT key appears to be a weak/default key. Please use a strong random key.");
        }

        log.info("JWT key validation passed: length={}, entropy={} bits",
                KEY.length(), String.format("%.2f", entropy));
    }

    /**
     * 计算字符串的熵值（比特）
     * 使用 HashMap 以支持完整 Unicode 字符集，避免数组越界
     */
    private double calculateEntropy(String str) {
        java.util.HashMap<Character, Integer> freq = new java.util.HashMap<>();
        for (char c : str.toCharArray()) {
            freq.merge(c, 1, Integer::sum);
        }

        double entropy = 0.0;
        int len = str.length();
        for (int f : freq.values()) {
            if (f > 0) {
                double p = (double) f / len;
                entropy -= p * (Math.log(p) / Math.log(2));
            }
        }
        return entropy * len;
    }

    /**
     * 检查是否为弱密钥
     */
    private boolean isWeakKey(String key) {
        String lower = key.toLowerCase();
        String[] weakPatterns = {
                "secret", "password", "123456", "qwerty",
                "default", "changeme", "admin", "test"
        };
        for (String pattern : weakPatterns) {
            if (lower.contains(pattern)) {
                return true;
            }
        }
        // 检查是否全是相同字符
        if (key.chars().distinct().count() < 10) {
            return true;
        }
        return false;
    }

    /**
     * 让指定Jwt令牌失效
     * @param headerToken 请求头中携带的令牌
     * @return 是否操作成功
     */
    public boolean invalidateJwt(String headerToken){
        String token = this.convertToken(headerToken);
        try {
            DecodedJWT verify = verifier.verify(token);
            return deleteToken(verify.getId(), verify.getExpiresAt());
        } catch (JWTVerificationException e) {
            return false;
        }
    }

    /**
     * 根据配置快速计算过期时间
     * @return 过期时间
     */
    public Date expireTime() {
        Calendar calendar = Calendar.getInstance();
        calendar.add(Calendar.HOUR, EXPIRE);
        return calendar.getTime();
    }

    /**
     * Computes an explicit token expiration timestamp from a custom TTL duration.
     *
     * @param ttl positive token lifetime
     * @return expiration date
     */
    public Date expireTime(Duration ttl) {
        if (ttl == null || ttl.isZero() || ttl.isNegative()) {
            return expireTime();
        }
        return Date.from(Instant.now().plus(ttl));
    }

    /**
     * Creates a short-lived access JWT from verified identity fields with an explicit expiration timestamp.
     *
     * @param userId account identifier
     * @param tenantId identity tenant identifier
     * @param username canonical username
     * @param role canonical role name (without ROLE_ prefix)
     * @param authVersion current account-wide session version
     * @param expireAt explicit access token expiration timestamp
     * @return signed JWT, or null when issuance is rate limited
     */
    public String createAccessJwt(Long userId,
                                  Long tenantId,
                                  String username,
                                  String role,
                                  Long authVersion,
                                  Date expireAt) {
        String scope = requireScope(role, tenantId, authVersion);
        if (!this.frequencyCheck(userId)) {
            return null;
        }
        Date effectiveExpire = expireAt != null ? expireAt : this.expireTime();
        return JWT.create()
                .withJWTId(UUID.randomUUID().toString())
                .withIssuer(ISSUER)
                .withAudience(AUDIENCE)
                .withClaim("id", userId)
                .withClaim("tenantId", tenantId)
                .withClaim("name", username)
                .withClaim("scope", scope)
                .withClaim("authVersion", authVersion)
                .withClaim("authorities", java.util.List.of("ROLE_" + role))
                .withExpiresAt(effectiveExpire)
                .withIssuedAt(new Date())
                .sign(algorithm);
    }

    /**
     * Creates a JWT containing the immutable identity scope and current account authorization version.
     *
     * @param user current authenticated principal
     * @param username canonical username
     * @param userId account identifier
     * @param tenantId identity tenant identifier
     * @param authVersion current account-wide session version
     * @return signed JWT, or null when issuance is rate limited
     */
    public String createJwt(UserDetails user, String username, Long userId, Long tenantId, Long authVersion) {
        String role = roleFromAuthorities(user);
        String scope = requireScope(role, tenantId, authVersion);
        if(this.frequencyCheck(userId)) {
            Date expire = this.expireTime();
            return JWT.create()
                    .withJWTId(UUID.randomUUID().toString())
                    .withIssuer(ISSUER)
                    .withAudience(AUDIENCE)
                    .withClaim("id", userId)
                    .withClaim("tenantId", tenantId)
                    .withClaim("name", username)
                    .withClaim("scope", scope)
                    .withClaim("authVersion", authVersion)
                    .withClaim("authorities", java.util.List.of("ROLE_" + role))
                    .withExpiresAt(expire)
                    .withIssuedAt(new Date())
                    .sign(algorithm);
        } else {
            return null;
        }
    }

    /**
     * 解析Jwt令牌
     * @param headerToken 请求头中携带的令牌
     * @return DecodedJWT
     */
    public DecodedJWT resolveJwt(String headerToken){
        String token = this.convertToken(headerToken);
        if(token == null) {
            return null;
        }
        try {
            DecodedJWT verify = verifier.verify(token);
            Map<String, Claim> claims = verify.getClaims();
            if (!hasRequiredIdentityClaims(verify, claims)) {
                return null;
            }
            if(this.isInvalidToken(verify.getId())) {
                return null;
            }
            return new Date().after(claims.get("exp").asDate()) ? null : verify;
        } catch (RuntimeException e) {
            log.debug("JWT verification failed: exceptionType={}", e.getClass().getSimpleName());
            return null;
        }
    }

    /**
     * 将jwt对象中的内容封装为UserDetails
     * @param jwt 已解析的Jwt对象
     * @return UserDetails
     */
    public UserDetails toUser(DecodedJWT jwt) {
        if (jwt == null || !hasRequiredIdentityClaims(jwt, jwt.getClaims())) {
            throw new IllegalArgumentException("Invalid authorization identity");
        }
        Map<String, Claim> claims = jwt.getClaims();
        String role = toRoleFromClaims(claims);
        java.util.List<String> authorities = new java.util.ArrayList<>();
        authorities.add("ROLE_" + role);
        if (UserRole.ROLE_PLATFORM_ADMIN.getRole().equals(role)) {
            authorities.addAll(PlatformPermissions.allCodes());
        }
        return User
                .withUsername(claims.get("name").asString())
                .password("******")
                .authorities(authorities.toArray(String[]::new))
                .build();
    }

    /**
     * 将jwt对象中的用户ID提取出来
     * @param jwt 已解析的Jwt对象
     * @return 用户ID
     */
    public Long toId(DecodedJWT jwt) {
        Map<String, Claim> claims = jwt.getClaims();
        return claims.get("id").asLong();
    }

    /**
     * 将jwt对象中的用户role提取出来
     * @param jwt 已解析的Jwt对象
     * @return 用户角色（如 "admin", "monitor", "user"）
     */
    public String toRole(DecodedJWT jwt) {
        return toRoleFromClaims(jwt.getClaims());
    }

    /**
     * 将jwt对象中的租户ID提取出来
     * @param jwt 已解析的Jwt对象
     * @return 租户ID
     */
    public Long toTenantId(DecodedJWT jwt) {
        Map<String, Claim> claims = jwt.getClaims();
        Claim tenantClaim = claims.get("tenantId");
        return tenantClaim == null ? null : tenantClaim.asLong();
    }

    /**
     * Extracts the closed-set identity scope from a verified JWT.
     *
     * @param jwt verified JWT
     * @return tenant or platform, otherwise null
     */
    public String toScope(DecodedJWT jwt) {
        Claim claim = jwt.getClaims().get("scope");
        return claim == null ? null : claim.asString();
    }

    /**
     * Extracts the account-wide authorization version from a verified JWT.
     *
     * @param jwt verified JWT
     * @return authorization version, otherwise null
     */
    public Long toAuthVersion(DecodedJWT jwt) {
        Claim claim = jwt.getClaims().get("authVersion");
        return claim == null ? null : claim.asLong();
    }

    /**
     * 刷新Jwt令牌
     * 基于现有的有效令牌生成新令牌，同时使旧令牌失效
     * @param headerToken 请求头中携带的令牌
     * @return 新的令牌，如果刷新失败返回null
     */
    public String refreshJwt(String headerToken) {
        DecodedJWT jwt = resolveJwt(headerToken);
        if (jwt == null) {
            return null;
        }

        Map<String, Claim> claims = jwt.getClaims();
        Long userId = claims.get("id").asLong();
        Long tenantId = claims.get("tenantId") != null ? claims.get("tenantId").asLong() : null;
        String username = claims.get("name").asString();
        String[] authorities = claims.get("authorities").asArray(String.class);
        String scope = claims.get("scope").asString();
        Long authVersion = claims.get("authVersion").asLong();

        // 频率检测
        if (!this.frequencyCheck(userId)) {
            log.warn("Token refresh rate limit exceeded for user: {}", userId);
            return null;
        }

        // 使旧令牌失效
        deleteToken(jwt.getId(), jwt.getExpiresAt());

        // 生成新令牌
        Date expire = this.expireTime();
        String newToken = JWT.create()
                .withJWTId(UUID.randomUUID().toString())
                .withIssuer(ISSUER)
                .withAudience(AUDIENCE)
                .withClaim("id", userId)
                .withClaim("tenantId", tenantId)
                .withClaim("name", username)
                .withClaim("scope", scope)
                .withClaim("authVersion", authVersion)
                .withClaim("authorities", java.util.Arrays.asList(authorities))
                .withExpiresAt(expire)
                .withIssuedAt(new Date())
                .sign(algorithm);

        log.info("Token refreshed for user: {}", userId);
        return newToken;
    }

    /**
     * Resolves the single role authority used by the platform identity model.
     */
    private String roleFromAuthorities(UserDetails user) {
        java.util.List<String> roles = user.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority)
                .filter(authority -> authority != null && authority.startsWith("ROLE_"))
                .map(authority -> authority.substring(5))
                .distinct()
                .toList();
        if (roles.size() != 1 || UserRole.getRole(roles.getFirst()) == UserRole.ROLE_NOOP) {
            throw new IllegalArgumentException("Exactly one supported role authority is required");
        }
        return roles.getFirst();
    }

    /**
     * Validates role, tenant and version before writing identity claims.
     */
    private String requireScope(String role, Long tenantId, Long authVersion) {
        UserRole userRole = UserRole.getRole(role);
        String scope = userRole.scope();
        if (scope == null || tenantId == null || tenantId < 0 || authVersion == null || authVersion < 0) {
            throw new IllegalArgumentException("Invalid authorization identity");
        }
        if (userRole == UserRole.ROLE_PLATFORM_ADMIN && tenantId != 0L) {
            throw new IllegalArgumentException("Invalid authorization identity");
        }
        return scope;
    }

    /**
     * Rejects pre-rollout or malformed identity tokens before authorization state lookup.
     */
    private boolean hasRequiredIdentityClaims(DecodedJWT jwt, Map<String, Claim> claims) {
        try {
            Long id = claims.get("id").asLong();
            Long tenantId = claims.get("tenantId").asLong();
            Long authVersion = claims.get("authVersion").asLong();
            String name = claims.get("name").asString();
            String scope = claims.get("scope").asString();
            String role = toRoleFromClaims(claims);
            UserRole userRole = UserRole.getRole(role);
            return StringUtils.hasText(jwt.getId())
                    && StringUtils.hasText(name)
                    && claims.get("exp").asDate() != null
                    && id != null && id > 0
                    && tenantId != null && tenantId >= 0
                    && authVersion != null && authVersion >= 0
                    && scope != null && scope.equals(userRole.scope())
                    && (userRole != UserRole.ROLE_PLATFORM_ADMIN || tenantId == 0L);
        } catch (RuntimeException exception) {
            return false;
        }
    }

    /**
     * Extracts the first role authority from raw claims without trusting arbitrary authorities.
     */
    private String toRoleFromClaims(Map<String, Claim> claims) {
        Claim authoritiesClaim = claims.get("authorities");
        if (authoritiesClaim == null || authoritiesClaim.isNull()) {
            return null;
        }
        java.util.List<String> authorities = authoritiesClaim.asList(String.class);
        if (authorities == null || authorities.size() != 1) {
            return null;
        }
        String authority = authorities.get(0);
        return authority != null && authority.startsWith("ROLE_") ? authority.substring(5) : null;
    }

    /**
     * 频率检测，防止用户高频申请Jwt令牌，并且采用阶段封禁机制
     * 如果已经提示无法登录的情况下用户还在刷，那么就封禁更长时间
     * @param userId 用户ID
     * @return 是否通过频率检测
     */
    private boolean frequencyCheck(Long userId){
        // 使用租户隔离的 Key
        String key = TenantKeyUtils.tenantKey(Const.JWT_FREQUENCY + userId);
        return utils.limitOnceUpgradeCheck(key, LIMIT_FREQUENCY, LIMIT_BASE, LIMIT_UPGRADE);
    }

    /**
     * 校验并转换请求头中的Token令牌
     * @param headerToken 请求头中的Token
     * @return 转换后的令牌
     */
    private String convertToken(String headerToken){
        if(headerToken == null || !headerToken.startsWith("Bearer ")) {
            return null;
        }
        return headerToken.substring(7);
    }

    // 黑名单冗余时间（1小时），防止边界问题
    private static final long BLACKLIST_BUFFER_MS = 3600_000L;

    /**
     * 将Token列入Redis黑名单中
     * 增加1小时冗余时间，确保即使存在时钟偏差或 Redis 重启恢复延迟，
     * 令牌仍然能被正确识别为无效
     * @param uuid 令牌ID
     * @param time 过期时间
     * @return 是否操作成功
     */
    private boolean deleteToken(String uuid, Date time){
        if(this.isInvalidToken(uuid)) {
            return false;
        }
        Date now = new Date();
        // 计算过期时间并添加冗余缓冲
        long expire = Math.max(time.getTime() - now.getTime() + BLACKLIST_BUFFER_MS, 0);
        // 使用租户隔离的 Key
        String key = TenantKeyUtils.tenantKey(Const.JWT_BLACK_LIST + uuid);
        template.opsForValue().set(key, "", expire, TimeUnit.MILLISECONDS);
        return true;
    }

    /**
     * 验证Token是否被列入Redis黑名单
     * @param uuid 令牌ID
     * @return 是否操作成功
     */
    private boolean isInvalidToken(String uuid){
        // 使用租户隔离的 Key
        String key = TenantKeyUtils.tenantKey(Const.JWT_BLACK_LIST + uuid);
        return Boolean.TRUE.equals(template.hasKey(key));
    }

    // ===== SSE 短期令牌相关方法 =====

    /**
     * 生成 SSE 短期令牌
     * 该令牌仅用于建立 SSE 连接，有效期极短（30秒），且为一次性使用
     *
     * @param userId   用户ID
     * @param tenantId 租户ID
     * @param role     用户角色
     * @param authVersion 签发 JWT 中已经验证的账户授权版本
     * @return SSE 短期令牌
     */
    public String createSseToken(Long userId, Long tenantId, String role, Long authVersion) {
        UserRole userRole = UserRole.getRole(role);
        if (userId == null || userId <= 0 || tenantId == null || tenantId < 0
                || !userRole.isTenantRole() || authVersion == null || authVersion < 0) {
            throw new IllegalArgumentException("Invalid SSE authorization identity");
        }
        String token = UUID.randomUUID().toString().replace("-", "");
        String key = TenantKeyUtils.tenantKey(Const.SSE_TOKEN_PREFIX + token, tenantId);
        String userIndexKey = TenantKeyUtils.tenantKey(Const.SSE_TOKEN_USER_INDEX_PREFIX + userId, tenantId);

        // 存储用户信息到 Redis，格式：userId:tenantId:role:authVersion
        String value = userId + ":" + tenantId + ":" + role + ":" + authVersion;
        template.opsForValue().set(key, value, Const.SSE_TOKEN_TTL, TimeUnit.SECONDS);
        template.opsForSet().add(userIndexKey, key);
        template.expire(userIndexKey, Const.SSE_TOKEN_TTL, TimeUnit.SECONDS);

        log.debug("SSE token created: userId={}, tenantId={}", userId, tenantId);
        return token;
    }

    /**
     * 验证并消费 SSE 短期令牌（一次性使用）
     * 验证成功后立即删除令牌，防止重放攻击
     *
     * @param token SSE 令牌
     * @return 用户信息数组 [userId, tenantId, role, authVersion]，验证失败返回 null
     */
    public String[] validateAndConsumeSseToken(String token) {
        if (token == null || token.isEmpty()) {
            return null;
        }

        String key = TenantKeyUtils.tenantKey(Const.SSE_TOKEN_PREFIX + token);

        // 原子性地获取并删除（防止并发消费）
        String value = template.opsForValue().getAndDelete(key);
        if (value == null) {
            log.debug("SSE token not found or already consumed");
            return null;
        }

        String[] parts = value.split(":", -1);
        if (parts.length != 4) {
            log.warn("Invalid SSE token payload format");
            return null;
        }

        try {
            Long userId = Long.parseLong(parts[0]);
            Long tenantId = Long.parseLong(parts[1]);
            Long authVersion = Long.parseLong(parts[3]);
            if (userId <= 0 || tenantId < 0 || authVersion < 0
                    || !UserRole.getRole(parts[2]).isTenantRole()) {
                log.warn("Invalid SSE token payload identity");
                return null;
            }
            String userIndexKey = TenantKeyUtils.tenantKey(Const.SSE_TOKEN_USER_INDEX_PREFIX + userId, tenantId);
            template.opsForSet().remove(userIndexKey, key);
        } catch (NumberFormatException exception) {
            log.warn("Invalid SSE token payload identity");
            return null;
        }

        log.debug("SSE token consumed");
        return parts;
    }

    /**
     * Deletes every outstanding SSE short token tracked for one account.
     *
     * @param tenantId account tenant
     * @param userId account identifier
     */
    public void invalidateUserSseTokens(Long tenantId, Long userId) {
        String indexKey = TenantKeyUtils.tenantKey(Const.SSE_TOKEN_USER_INDEX_PREFIX + userId, tenantId);
        java.util.Set<String> tokenKeys = template.opsForSet().members(indexKey);
        if (tokenKeys != null && !tokenKeys.isEmpty()) {
            template.delete(tokenKeys);
        }
        template.delete(indexKey);
    }
}
