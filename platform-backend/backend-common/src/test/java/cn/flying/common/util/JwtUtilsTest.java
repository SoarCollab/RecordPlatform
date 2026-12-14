package cn.flying.common.util;

import com.auth0.jwt.JWT;
import com.auth0.jwt.algorithms.Algorithm;
import com.auth0.jwt.interfaces.DecodedJWT;
import cn.flying.common.constant.PlatformPermissions;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.SetOperations;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.test.util.ReflectionTestUtils;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Date;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@DisplayName("JwtUtils Tests")
@ExtendWith(MockitoExtension.class)
class JwtUtilsTest {

    @Mock
    private StringRedisTemplate redisTemplate;

    @Mock
    private ValueOperations<String, String> valueOperations;

    @Mock
    private SetOperations<String, String> setOperations;

    @Mock
    private FlowUtils flowUtils;

    private JwtUtils jwtUtils;

    // Strong random test key (64 characters for good entropy, avoids weak patterns)
    private static final String TEST_KEY = "JwtUniqueKeyForUnit2026RandomSecureTokenGenXyZ789AbCdEfGhIjKlMnOp";
    private static final int TEST_EXPIRE = 24;
    private static final int TEST_LIMIT_BASE = 60;
    private static final int TEST_LIMIT_UPGRADE = 300;
    private static final int TEST_LIMIT_FREQUENCY = 5;

    private MockedStatic<TenantKeyUtils> tenantKeyUtilsMock;

    @BeforeEach
    void setUp() {
        jwtUtils = new JwtUtils();

        // Set @Value fields using reflection
        ReflectionTestUtils.setField(jwtUtils, "KEY", TEST_KEY);
        ReflectionTestUtils.setField(jwtUtils, "EXPIRE", TEST_EXPIRE);
        ReflectionTestUtils.setField(jwtUtils, "LIMIT_BASE", TEST_LIMIT_BASE);
        ReflectionTestUtils.setField(jwtUtils, "LIMIT_UPGRADE", TEST_LIMIT_UPGRADE);
        ReflectionTestUtils.setField(jwtUtils, "LIMIT_FREQUENCY", TEST_LIMIT_FREQUENCY);

        // Set @Resource fields
        ReflectionTestUtils.setField(jwtUtils, "template", redisTemplate);
        ReflectionTestUtils.setField(jwtUtils, "utils", flowUtils);

        // Initialize algorithm and verifier (simulate @PostConstruct)
        ReflectionTestUtils.invokeMethod(jwtUtils, "init");

        // Mock TenantKeyUtils static method
        tenantKeyUtilsMock = mockStatic(TenantKeyUtils.class);
        tenantKeyUtilsMock.when(() -> TenantKeyUtils.tenantKey(anyString()))
                .thenAnswer(invocation -> invocation.getArgument(0));
        tenantKeyUtilsMock.when(() -> TenantKeyUtils.tenantKey(anyString(), anyLong()))
                .thenAnswer(invocation -> invocation.getArgument(0));
        lenient().when(redisTemplate.opsForSet()).thenReturn(setOperations);
    }

    @AfterEach
    void tearDown() {
        if (tenantKeyUtilsMock != null) {
            tenantKeyUtilsMock.close();
        }
    }

    @Nested
    @DisplayName("Key Validation Tests")
    class KeyValidationTests {

        @Test
        @DisplayName("should throw for null key")
        void validateKey_throwsForNullKey() {
            JwtUtils newJwtUtils = new JwtUtils();
            ReflectionTestUtils.setField(newJwtUtils, "KEY", null);

            assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(newJwtUtils, "validateKey"))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("JWT key must be provided");
        }

        @Test
        @DisplayName("should throw for short key")
        void validateKey_throwsForShortKey() {
            JwtUtils newJwtUtils = new JwtUtils();
            ReflectionTestUtils.setField(newJwtUtils, "KEY", "shortkey");

            assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(newJwtUtils, "validateKey"))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("at least 32 characters");
        }

        @Test
        @DisplayName("should throw for weak key containing password")
        void validateKey_throwsForWeakKey() {
            JwtUtils newJwtUtils = new JwtUtils();
            ReflectionTestUtils.setField(newJwtUtils, "KEY", "mySecretPasswordKeyThatIs32Chars!");

            assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(newJwtUtils, "validateKey"))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("weak/default key");
        }

        @Test
        @DisplayName("should accept valid strong key")
        void validateKey_acceptsStrongKey() {
            JwtUtils newJwtUtils = new JwtUtils();
            ReflectionTestUtils.setField(newJwtUtils, "KEY", TEST_KEY);

            assertThatCode(() -> ReflectionTestUtils.invokeMethod(newJwtUtils, "validateKey"))
                    .doesNotThrowAnyException();
        }

        @Test
        @DisplayName("should throw for key with low character diversity")
        void validateKey_throwsForLowDiversity() {
            JwtUtils newJwtUtils = new JwtUtils();
            // Key with less than 10 distinct characters
            ReflectionTestUtils.setField(newJwtUtils, "KEY", "aaaaaaaabbbbbbbbccccccccdddddddd");

            assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(newJwtUtils, "validateKey"))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("weak/default key");
        }
    }

    @Nested
    @DisplayName("Token Creation Tests")
    class TokenCreationTests {

        @Test
        @DisplayName("should create JWT for valid user")
        void createJwt_createsTokenForValidUser() {
            UserDetails user = User.withUsername("testuser")
                    .password("password")
                    .authorities(new SimpleGrantedAuthority("ROLE_user"))
                    .build();

            when(flowUtils.limitOnceUpgradeCheck(anyString(), anyInt(), anyInt(), anyInt()))
                    .thenReturn(true);

            String token = jwtUtils.createJwt(user, "testuser", 123L, 1L, 0L);

            assertThat(token).isNotNull();
            assertThat(token).isNotEmpty();
            // Token should be a valid JWT with 3 parts
            assertThat(token.split("\\.")).hasSize(3);
        }

        @Test
        @DisplayName("should return null when rate limited")
        void createJwt_returnsNullWhenRateLimited() {
            UserDetails user = User.withUsername("testuser")
                    .password("password")
                    .authorities(new SimpleGrantedAuthority("ROLE_user"))
                    .build();

            when(flowUtils.limitOnceUpgradeCheck(anyString(), anyInt(), anyInt(), anyInt()))
                    .thenReturn(false);

            String token = jwtUtils.createJwt(user, "testuser", 123L, 1L, 0L);

            assertThat(token).isNull();
        }

        @Test
        @DisplayName("should include correct claims in token")
        void createJwt_includesCorrectClaims() {
            UserDetails user = User.withUsername("testuser")
                    .password("password")
                    .authorities(new SimpleGrantedAuthority("ROLE_admin"))
                    .build();

            when(flowUtils.limitOnceUpgradeCheck(anyString(), anyInt(), anyInt(), anyInt()))
                    .thenReturn(true);
            when(redisTemplate.hasKey(anyString())).thenReturn(false);

            String token = jwtUtils.createJwt(user, "testuser", 456L, 789L, 0L);
            DecodedJWT jwt = jwtUtils.resolveJwt("Bearer " + token);

            assertThat(jwt).isNotNull();
            assertThat(jwtUtils.toId(jwt)).isEqualTo(456L);
            assertThat(jwtUtils.toTenantId(jwt)).isEqualTo(789L);
            assertThat(jwt.getClaim("name").asString()).isEqualTo("testuser");
            assertThat(jwtUtils.toScope(jwt)).isEqualTo("tenant");
            assertThat(jwtUtils.toAuthVersion(jwt)).isZero();
        }

        @Test
        @DisplayName("should issue platform scope only for a tenant-zero platform administrator")
        void createJwt_issuesBoundPlatformIdentity() {
            UserDetails user = User.withUsername("operator")
                    .password("password")
                    .authorities(new SimpleGrantedAuthority("ROLE_platform_admin"))
                    .build();
            when(flowUtils.limitOnceUpgradeCheck(anyString(), anyInt(), anyInt(), anyInt())).thenReturn(true);
            when(redisTemplate.hasKey(anyString())).thenReturn(false);

            String token = jwtUtils.createJwt(user, "operator", 900L, 0L, 7L);
            DecodedJWT jwt = jwtUtils.resolveJwt("Bearer " + token);

            assertThat(jwt).isNotNull();
            assertThat(jwtUtils.toScope(jwt)).isEqualTo("platform");
            assertThat(jwtUtils.toAuthVersion(jwt)).isEqualTo(7L);
            assertThat(jwtUtils.toTenantId(jwt)).isZero();
            assertThat(jwtUtils.toRole(jwt)).isEqualTo("platform_admin");
            assertThat(jwt.getClaim("authorities").asList(String.class)).containsExactly("ROLE_platform_admin");
            UserDetails principal = jwtUtils.toUser(jwt);
            assertThat(principal.getAuthorities()).extracting(authority -> authority.getAuthority())
                    .containsAll(PlatformPermissions.allCodes())
                    .contains("ROLE_platform_admin")
                    .hasSize(PlatformPermissions.allCodes().size() + 1);

            String reissued = jwtUtils.createJwt(principal, "operator", 900L, 0L, 7L);
            assertThat(JWT.decode(reissued).getClaim("authorities").asList(String.class))
                    .containsExactly("ROLE_platform_admin");
        }

        @Test
        @DisplayName("should reject a platform administrator bound to a business tenant")
        void createJwt_rejectsPlatformIdentityOutsideSystemTenant() {
            UserDetails user = User.withUsername("operator")
                    .password("password")
                    .authorities(new SimpleGrantedAuthority("ROLE_platform_admin"))
                    .build();

            assertThatThrownBy(() -> jwtUtils.createJwt(user, "operator", 900L, 42L, 0L))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("Invalid authorization identity");
            verifyNoInteractions(flowUtils);
        }

        @Test
        @DisplayName("should reject a missing tenant identity")
        void createJwt_rejectsMissingTenantIdentity() {
            UserDetails user = User.withUsername("operator")
                    .password("password")
                    .authorities(new SimpleGrantedAuthority("ROLE_user"))
                    .build();

            assertThatThrownBy(() -> jwtUtils.createJwt(user, "operator", 900L, null, 0L))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("Invalid authorization identity");
            verifyNoInteractions(flowUtils);
        }

        @Test
        @DisplayName("should reject principals with more than one role authority")
        void createJwt_rejectsMultipleRoleAuthorities() {
            UserDetails user = User.withUsername("operator")
                    .password("password")
                    .authorities(
                            new SimpleGrantedAuthority("ROLE_admin"),
                            new SimpleGrantedAuthority("ROLE_user"))
                    .build();

            assertThatThrownBy(() -> jwtUtils.createJwt(user, "operator", 900L, 42L, 0L))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("Exactly one supported role authority is required");
            verifyNoInteractions(flowUtils);
        }

        @Test
        @DisplayName("should reject principals with an unsupported role authority")
        void createJwt_rejectsUnsupportedRoleAuthority() {
            UserDetails user = User.withUsername("operator")
                    .password("password")
                    .authorities(new SimpleGrantedAuthority("ROLE_root"))
                    .build();

            assertThatThrownBy(() -> jwtUtils.createJwt(user, "operator", 900L, 42L, 0L))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("Exactly one supported role authority is required");
            verifyNoInteractions(flowUtils);
        }
    }

    @Nested
    @DisplayName("Token Resolution Tests")
    class TokenResolutionTests {

        private String createValidToken() {
            UserDetails user = User.withUsername("testuser")
                    .password("password")
                    .authorities(new SimpleGrantedAuthority("ROLE_user"))
                    .build();

            when(flowUtils.limitOnceUpgradeCheck(anyString(), anyInt(), anyInt(), anyInt()))
                    .thenReturn(true);

            return jwtUtils.createJwt(user, "testuser", 123L, 1L, 0L);
        }

        @Test
        @DisplayName("should resolve valid token")
        void resolveJwt_resolvesValidToken() {
            String token = createValidToken();
            when(redisTemplate.hasKey(anyString())).thenReturn(false);

            DecodedJWT jwt = jwtUtils.resolveJwt("Bearer " + token);

            assertThat(jwt).isNotNull();
            assertThat(jwt.getClaim("id").asLong()).isEqualTo(123L);
        }

        @Test
        @DisplayName("should return null for null token")
        void resolveJwt_returnsNullForNull() {
            DecodedJWT jwt = jwtUtils.resolveJwt(null);

            assertThat(jwt).isNull();
        }

        @Test
        @DisplayName("should return null for empty token")
        void resolveJwt_returnsNullForEmpty() {
            DecodedJWT jwt = jwtUtils.resolveJwt("");

            assertThat(jwt).isNull();
        }

        @Test
        @DisplayName("should return null for token without Bearer prefix")
        void resolveJwt_returnsNullWithoutBearerPrefix() {
            String token = createValidToken();

            DecodedJWT jwt = jwtUtils.resolveJwt(token);

            assertThat(jwt).isNull();
        }

        @Test
        @DisplayName("should return null for blacklisted token")
        void resolveJwt_returnsNullForBlacklistedToken() {
            String token = createValidToken();
            when(redisTemplate.hasKey(anyString())).thenReturn(true);

            DecodedJWT jwt = jwtUtils.resolveJwt("Bearer " + token);

            assertThat(jwt).isNull();
        }

        @Test
        @DisplayName("should return null for invalid token")
        void resolveJwt_returnsNullForInvalidToken() {
            DecodedJWT jwt = jwtUtils.resolveJwt("Bearer invalid.token.here");

            assertThat(jwt).isNull();
        }

        @Test
        @DisplayName("should reject a signed token without a JWT identifier before Redis lookup")
        void resolveJwt_rejectsMissingJwtIdBeforeBlacklistLookup() {
            String token = signedIdentityToken(null, "testuser");

            assertThat(jwtUtils.resolveJwt("Bearer " + token)).isNull();

            verify(redisTemplate, never()).hasKey(anyString());
        }

        @Test
        @DisplayName("should reject a signed token with a blank account name before Redis lookup")
        void resolveJwt_rejectsBlankNameBeforeBlacklistLookup() {
            String token = signedIdentityToken("token-id", " ");

            assertThat(jwtUtils.resolveJwt("Bearer " + token)).isNull();

            verify(redisTemplate, never()).hasKey(anyString());
        }

        /** Signs a structurally controlled token to exercise required-claim rejection. */
        private String signedIdentityToken(String jwtId, String name) {
            Algorithm algorithm = (Algorithm) ReflectionTestUtils.getField(jwtUtils, "algorithm");
            var builder = JWT.create()
                    .withIssuer("record-platform")
                    .withAudience("record-platform-api")
                    .withClaim("id", 123L)
                    .withClaim("tenantId", 1L)
                    .withClaim("name", name)
                    .withClaim("scope", "tenant")
                    .withClaim("authVersion", 0L)
                    .withClaim("authorities", List.of("ROLE_user"))
                    .withExpiresAt(new Date(System.currentTimeMillis() + 60_000));
            if (jwtId != null) {
                builder.withJWTId(jwtId);
            }
            return builder.sign(algorithm);
        }
    }

    @Nested
    @DisplayName("Token Invalidation Tests")
    class TokenInvalidationTests {

        @Test
        @DisplayName("should invalidate valid token")
        void invalidateJwt_invalidatesValidToken() {
            UserDetails user = User.withUsername("testuser")
                    .password("password")
                    .authorities(new SimpleGrantedAuthority("ROLE_user"))
                    .build();

            when(flowUtils.limitOnceUpgradeCheck(anyString(), anyInt(), anyInt(), anyInt()))
                    .thenReturn(true);
            when(redisTemplate.hasKey(anyString())).thenReturn(false);
            when(redisTemplate.opsForValue()).thenReturn(valueOperations);

            String token = jwtUtils.createJwt(user, "testuser", 123L, 1L, 0L);
            boolean result = jwtUtils.invalidateJwt("Bearer " + token);

            assertThat(result).isTrue();
            verify(valueOperations).set(anyString(), eq(""), anyLong(), eq(TimeUnit.MILLISECONDS));
        }

        @Test
        @DisplayName("should return false for invalid token format")
        void invalidateJwt_returnsFalseForInvalidToken() {
            boolean result = jwtUtils.invalidateJwt("Bearer invalid.token");

            assertThat(result).isFalse();
        }

        @Test
        @DisplayName("should return false for already blacklisted token")
        void invalidateJwt_returnsFalseForAlreadyBlacklisted() {
            UserDetails user = User.withUsername("testuser")
                    .password("password")
                    .authorities(new SimpleGrantedAuthority("ROLE_user"))
                    .build();

            when(flowUtils.limitOnceUpgradeCheck(anyString(), anyInt(), anyInt(), anyInt()))
                    .thenReturn(true);
            when(redisTemplate.hasKey(anyString())).thenReturn(true);

            String token = jwtUtils.createJwt(user, "testuser", 123L, 1L, 0L);
            boolean result = jwtUtils.invalidateJwt("Bearer " + token);

            assertThat(result).isFalse();
        }
    }

    @Nested
    @DisplayName("User Extraction Tests")
    class UserExtractionTests {

        private DecodedJWT createAndResolveToken() {
            UserDetails user = User.withUsername("testuser")
                    .password("password")
                    .authorities(new SimpleGrantedAuthority("ROLE_admin"))
                    .build();

            when(flowUtils.limitOnceUpgradeCheck(anyString(), anyInt(), anyInt(), anyInt()))
                    .thenReturn(true);
            when(redisTemplate.hasKey(anyString())).thenReturn(false);

            String token = jwtUtils.createJwt(user, "testuser", 123L, 456L, 0L);
            return jwtUtils.resolveJwt("Bearer " + token);
        }

        @Test
        @DisplayName("should extract user details from JWT")
        void toUser_extractsUserDetails() {
            DecodedJWT jwt = createAndResolveToken();

            UserDetails user = jwtUtils.toUser(jwt);

            assertThat(user.getUsername()).isEqualTo("testuser");
            assertThat(user.getAuthorities())
                    .extracting(auth -> auth.getAuthority())
                    .containsExactly("ROLE_admin");
        }

        @Test
        @DisplayName("should extract user ID from JWT")
        void toId_extractsUserId() {
            DecodedJWT jwt = createAndResolveToken();

            Long id = jwtUtils.toId(jwt);

            assertThat(id).isEqualTo(123L);
        }

        @Test
        @DisplayName("should extract tenant ID from JWT")
        void toTenantId_extractsTenantId() {
            DecodedJWT jwt = createAndResolveToken();

            Long tenantId = jwtUtils.toTenantId(jwt);

            assertThat(tenantId).isEqualTo(456L);
        }

        @Test
        @DisplayName("should extract role from JWT")
        void toRole_extractsRole() {
            DecodedJWT jwt = createAndResolveToken();

            String role = jwtUtils.toRole(jwt);

            assertThat(role).isEqualTo("admin");
        }

        @Test
        @DisplayName("should return null for absent optional identity claims")
        void extraction_returnsNullForAbsentIdentityClaims() {
            String token = JWT.create().sign(Algorithm.HMAC512(TEST_KEY));
            DecodedJWT jwt = JWT.decode(token);

            assertThat(jwtUtils.toTenantId(jwt)).isNull();
            assertThat(jwtUtils.toScope(jwt)).isNull();
            assertThat(jwtUtils.toAuthVersion(jwt)).isNull();
            assertThat(jwtUtils.toRole(jwt)).isNull();
        }

        /** Invalid conversions cannot bypass the same identity checks used during JWT resolution. */
        @Test
        void toUserRejectsMissingIdentityAndNullToken() {
            DecodedJWT incomplete = JWT.decode(JWT.create().withClaim("name", "operator")
                    .sign(Algorithm.HMAC512(TEST_KEY)));
            assertThatThrownBy(() -> jwtUtils.toUser(incomplete)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> jwtUtils.toUser(null)).isInstanceOf(IllegalArgumentException.class);
        }

        /** Embedded permission claims, conflicting roles and invalid platform scope all fail closed. */
        @Test
        void toUserRejectsAuthorityAndScopeInjection() {
            List<DecodedJWT> invalidTokens = List.of(
                    identityToken(0L, "platform", List.of("ROLE_platform_admin", "platform:tenant:write")),
                    identityToken(0L, "platform", List.of("ROLE_platform_admin", "ROLE_admin")),
                    identityToken(91L, "platform", List.of("ROLE_platform_admin")),
                    identityToken(0L, "tenant", List.of("ROLE_platform_admin")),
                    identityToken(0L, "platform", List.of("ROLE_admin")),
                    identityToken(91L, "tenant", List.of("ROLE_admin", "platform:tenant:write")));
            for (DecodedJWT invalid : invalidTokens) {
                assertThatThrownBy(() -> jwtUtils.toUser(invalid)).isInstanceOf(IllegalArgumentException.class);
            }
        }

        /** Tenant-zero legacy administrators retain a tenant role without platform capabilities. */
        @Test
        void toUserDoesNotPromoteLegacySystemTenantAdmin() {
            UserDetails principal = jwtUtils.toUser(identityToken(0L, "tenant", List.of("ROLE_admin")));
            assertThat(principal.getAuthorities()).extracting(authority -> authority.getAuthority())
                    .containsExactly("ROLE_admin");
        }

        /** Builds signed complete claim fixtures while letting each case vary only its identity boundary. */
        private DecodedJWT identityToken(Long tenantId, String scope, List<String> authorities) {
            return JWT.decode(JWT.create().withJWTId("identity-conversion")
                    .withClaim("id", 17L).withClaim("name", "operator")
                    .withClaim("tenantId", tenantId).withClaim("scope", scope).withClaim("authVersion", 0L)
                    .withClaim("authorities", authorities).withExpiresAt(new Date(System.currentTimeMillis() + 60000))
                    .sign(Algorithm.HMAC512(TEST_KEY)));
        }
    }

    @Nested
    @DisplayName("Token Refresh Tests")
    class TokenRefreshTests {

        @Test
        @DisplayName("should refresh valid token")
        void refreshJwt_refreshesValidToken() {
            UserDetails user = User.withUsername("testuser")
                    .password("password")
                    .authorities(new SimpleGrantedAuthority("ROLE_user"))
                    .build();

            when(flowUtils.limitOnceUpgradeCheck(anyString(), anyInt(), anyInt(), anyInt()))
                    .thenReturn(true);
            when(redisTemplate.hasKey(anyString())).thenReturn(false);
            when(redisTemplate.opsForValue()).thenReturn(valueOperations);

            String originalToken = jwtUtils.createJwt(user, "testuser", 123L, 1L, 0L);
            String refreshedToken = jwtUtils.refreshJwt("Bearer " + originalToken);

            assertThat(refreshedToken).isNotNull();
            assertThat(refreshedToken).isNotEqualTo(originalToken);
        }

        @Test
        @DisplayName("should return null when refreshing with invalid token")
        void refreshJwt_returnsNullForInvalidToken() {
            String refreshedToken = jwtUtils.refreshJwt("Bearer invalid.token");

            assertThat(refreshedToken).isNull();
        }

        @Test
        @DisplayName("should return null when rate limited during refresh")
        void refreshJwt_returnsNullWhenRateLimited() {
            UserDetails user = User.withUsername("testuser")
                    .password("password")
                    .authorities(new SimpleGrantedAuthority("ROLE_user"))
                    .build();

            // First call succeeds (for creating original token)
            // Second call fails (for refresh)
            when(flowUtils.limitOnceUpgradeCheck(anyString(), anyInt(), anyInt(), anyInt()))
                    .thenReturn(true)
                    .thenReturn(false);
            when(redisTemplate.hasKey(anyString())).thenReturn(false);

            String originalToken = jwtUtils.createJwt(user, "testuser", 123L, 1L, 0L);
            String refreshedToken = jwtUtils.refreshJwt("Bearer " + originalToken);

            assertThat(refreshedToken).isNull();
        }
    }

    @Nested
    @DisplayName("SSE Token Tests")
    class SseTokenTests {

        @Test
        @DisplayName("should create SSE token")
        void createSseToken_createsToken() {
            when(redisTemplate.opsForValue()).thenReturn(valueOperations);

            String token = jwtUtils.createSseToken(123L, 456L, "user", 7L);

            assertThat(token).isNotNull();
            assertThat(token).hasSize(32); // UUID without dashes
            verify(valueOperations).set(
                    contains("sse:token:"),
                    eq("123:456:user:7"),
                    eq(Const.SSE_TOKEN_TTL),
                    eq(TimeUnit.SECONDS));
        }

        @Test
        @DisplayName("should validate and consume SSE token")
        void validateAndConsumeSseToken_validatesToken() {
            when(redisTemplate.opsForValue()).thenReturn(valueOperations);
            when(valueOperations.getAndDelete(anyString())).thenReturn("123:456:admin:7");

            String[] result = jwtUtils.validateAndConsumeSseToken("test-token");

            assertThat(result).isNotNull();
            assertThat(result).hasSize(4);
            assertThat(result[0]).isEqualTo("123");
            assertThat(result[1]).isEqualTo("456");
            assertThat(result[2]).isEqualTo("admin");
            assertThat(result[3]).isEqualTo("7");
        }

        @Test
        @DisplayName("should return null for already consumed token")
        void validateAndConsumeSseToken_returnsNullForConsumed() {
            when(redisTemplate.opsForValue()).thenReturn(valueOperations);
            when(valueOperations.getAndDelete(anyString())).thenReturn(null);

            String[] result = jwtUtils.validateAndConsumeSseToken("consumed-token");

            assertThat(result).isNull();
        }

        @Test
        @DisplayName("should return null for null token")
        void validateAndConsumeSseToken_returnsNullForNull() {
            String[] result = jwtUtils.validateAndConsumeSseToken(null);

            assertThat(result).isNull();
        }

        @Test
        @DisplayName("should return null for empty token")
        void validateAndConsumeSseToken_returnsNullForEmpty() {
            String[] result = jwtUtils.validateAndConsumeSseToken("");

            assertThat(result).isNull();
        }

        @Test
        @DisplayName("should return null for invalid format")
        void validateAndConsumeSseToken_returnsNullForInvalidFormat() {
            when(redisTemplate.opsForValue()).thenReturn(valueOperations);
            when(valueOperations.getAndDelete(anyString())).thenReturn("invalid-format");

            String[] result = jwtUtils.validateAndConsumeSseToken("malformed-token");

            assertThat(result).isNull();
        }

        @Test
        @DisplayName("should reject legacy payloads without an authorization version")
        void validateAndConsumeSseToken_rejectsLegacyPayload() {
            when(redisTemplate.opsForValue()).thenReturn(valueOperations);
            when(valueOperations.getAndDelete(anyString())).thenReturn("123:456:user");

            assertThat(jwtUtils.validateAndConsumeSseToken("legacy-token")).isNull();
        }

        /** Rejects malformed numeric and unsupported-role identities after one-time consumption. */
        @Test
        @DisplayName("should reject malformed SSE identities")
        void validateAndConsumeSseToken_rejectsMalformedIdentity() {
            when(redisTemplate.opsForValue()).thenReturn(valueOperations);
            when(valueOperations.getAndDelete(anyString())).thenReturn(
                    "bad:456:user:7",
                    "0:456:user:7",
                    "123:-1:user:7",
                    "123:456:platform_admin:7",
                    "123:456:user:-1");

            assertThat(jwtUtils.validateAndConsumeSseToken("bad-number")).isNull();
            assertThat(jwtUtils.validateAndConsumeSseToken("bad-user")).isNull();
            assertThat(jwtUtils.validateAndConsumeSseToken("bad-tenant")).isNull();
            assertThat(jwtUtils.validateAndConsumeSseToken("bad-role")).isNull();
            assertThat(jwtUtils.validateAndConsumeSseToken("bad-version")).isNull();
        }

        /** Rejects invalid short-token inputs before writing Redis state. */
        @Test
        @DisplayName("should reject invalid SSE token issuance identities")
        void createSseToken_rejectsInvalidIdentity() {
            assertThatThrownBy(() -> jwtUtils.createSseToken(null, 456L, "user", 0L))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> jwtUtils.createSseToken(0L, 456L, "user", 0L))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> jwtUtils.createSseToken(123L, -1L, "user", 0L))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> jwtUtils.createSseToken(123L, 456L, "platform_admin", 0L))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> jwtUtils.createSseToken(123L, 456L, "user", -1L))
                    .isInstanceOf(IllegalArgumentException.class);

            verify(redisTemplate, never()).opsForValue();
        }

        /** Deletes all indexed one-time tokens before deleting the per-account index. */
        @Test
        @DisplayName("should invalidate every outstanding SSE token")
        void invalidateUserSseTokens_deletesIndexedTokens() {
            when(setOperations.members(anyString())).thenReturn(java.util.Set.of("token-key-a", "token-key-b"));

            jwtUtils.invalidateUserSseTokens(456L, 123L);

            verify(redisTemplate).delete(java.util.Set.of("token-key-a", "token-key-b"));
            verify(redisTemplate).delete(Const.SSE_TOKEN_USER_INDEX_PREFIX + 123L);
        }

        /** Empty indexes still get removed without issuing a bulk delete. */
        @Test
        @DisplayName("should remove an empty SSE token index")
        void invalidateUserSseTokens_removesEmptyIndex() {
            when(setOperations.members(anyString())).thenReturn(null);

            jwtUtils.invalidateUserSseTokens(456L, 123L);

            verify(redisTemplate, never()).delete(any(java.util.Collection.class));
            verify(redisTemplate).delete(Const.SSE_TOKEN_USER_INDEX_PREFIX + 123L);
        }

        /**
         * 验证创建、未命中和损坏载荷日志都不会包含一次性短令牌原文。
         */
        @Test
        @DisplayName("should never log raw SSE tokens")
        void sseTokenOperations_neverLogRawTokens() {
            when(redisTemplate.opsForValue()).thenReturn(valueOperations);
            when(valueOperations.getAndDelete(anyString()))
                    .thenReturn(null, "invalid-format");

            Logger jwtLogger = (Logger) LoggerFactory.getLogger(JwtUtils.class);
            Level previousLevel = jwtLogger.getLevel();
            ListAppender<ILoggingEvent> appender = new ListAppender<>();
            appender.start();
            jwtLogger.setLevel(Level.DEBUG);
            jwtLogger.addAppender(appender);
            List<String> sensitiveTokens = new java.util.ArrayList<>();
            try {
                sensitiveTokens.add(jwtUtils.createSseToken(123L, 456L, "user", 7L));
                sensitiveTokens.add("missing-sensitive-sse-token");
                sensitiveTokens.add("malformed-sensitive-sse-token");
                assertThat(jwtUtils.validateAndConsumeSseToken(sensitiveTokens.get(1))).isNull();
                assertThat(jwtUtils.validateAndConsumeSseToken(sensitiveTokens.get(2))).isNull();
            } finally {
                jwtLogger.detachAppender(appender);
                jwtLogger.setLevel(previousLevel);
                appender.stop();
            }

            List<String> messages = appender.list.stream()
                    .map(ILoggingEvent::getFormattedMessage)
                    .toList();
            assertThat(messages).allSatisfy(message ->
                    assertThat(sensitiveTokens).noneMatch(message::contains));
        }
    }

    @Nested
    @DisplayName("Expire Time Tests")
    class ExpireTimeTests {

        @Test
        @DisplayName("should calculate expire time correctly")
        void expireTime_calculatesCorrectly() {
            java.util.Date before = new java.util.Date();
            java.util.Date expire = jwtUtils.expireTime();
            java.util.Date after = new java.util.Date();

            // Expire should be approximately EXPIRE hours from now
            long expectedMs = TEST_EXPIRE * 60 * 60 * 1000L;
            assertThat(expire.getTime() - before.getTime())
                    .isGreaterThanOrEqualTo(expectedMs - 1000)
                    .isLessThanOrEqualTo(after.getTime() - before.getTime() + expectedMs + 1000);
        }

        @Test
        @DisplayName("should compute custom TTL expireTime and issue short-lived access JWT")
        void createAccessJwt_supportsCustomTtlAndRateLimit() {
            java.util.Date customExp = jwtUtils.expireTime(java.time.Duration.ofMinutes(15));
            assertThat(customExp.getTime() - System.currentTimeMillis())
                    .isBetween(14 * 60_000L, 16 * 60_000L);
            // Zero/negative/null TTL falls back to default expireTime()
            assertThat(jwtUtils.expireTime(null).getTime() - System.currentTimeMillis())
                    .isGreaterThan(3600_000L);
            assertThat(jwtUtils.expireTime(java.time.Duration.ZERO).getTime() - System.currentTimeMillis())
                    .isGreaterThan(3600_000L);
            assertThat(jwtUtils.expireTime(java.time.Duration.ofSeconds(-5)).getTime() - System.currentTimeMillis())
                    .isGreaterThan(3600_000L);

            when(flowUtils.limitOnceUpgradeCheck(anyString(), anyInt(), anyInt(), anyInt()))
                    .thenReturn(true, true, false);
            when(redisTemplate.hasKey(anyString())).thenReturn(false);

            String token = jwtUtils.createAccessJwt(42L, 7L, "alice", "user", 3L, customExp);
            assertThat(token).isNotBlank();
            DecodedJWT decoded = jwtUtils.resolveJwt("Bearer " + token);
            assertThat(decoded).isNotNull();
            assertThat(jwtUtils.toId(decoded)).isEqualTo(42L);
            assertThat(jwtUtils.toTenantId(decoded)).isEqualTo(7L);
            assertThat(jwtUtils.toRole(decoded)).isEqualTo("user");
            assertThat(jwtUtils.toScope(decoded)).isEqualTo("tenant");
            assertThat(jwtUtils.toAuthVersion(decoded)).isEqualTo(3L);

            String fallbackExpireToken = jwtUtils.createAccessJwt(42L, 7L, "alice", "user", 3L, null);
            assertThat(fallbackExpireToken).isNotBlank();

            String rateLimited = jwtUtils.createAccessJwt(42L, 7L, "alice", "user", 3L, customExp);
            assertThat(rateLimited).isNull();
        }
    }
}
