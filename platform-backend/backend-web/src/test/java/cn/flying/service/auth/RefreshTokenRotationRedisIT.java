package cn.flying.service.auth;

import cn.flying.dao.dto.Account;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Verifies atomic refresh-token rotation and family reuse revocation against a real Redis instance.
 */
@Testcontainers(disabledWithoutDocker = false)
class RefreshTokenRotationRedisIT {

    @Container
    private static final GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse("redis:7-alpine"))
            .withExposedPorts(6379);

    private static LettuceConnectionFactory connectionFactory;
    private static StringRedisTemplate redisTemplate;

    @BeforeAll
    static void connectRedis() {
        RedisStandaloneConfiguration configuration = new RedisStandaloneConfiguration(
                REDIS.getHost(), REDIS.getMappedPort(6379));
        connectionFactory = new LettuceConnectionFactory(configuration);
        connectionFactory.afterPropertiesSet();
        connectionFactory.start();
        redisTemplate = new StringRedisTemplate(connectionFactory);
        redisTemplate.afterPropertiesSet();
    }

    @BeforeEach
    void clearRedis() {
        redisTemplate.execute((RedisCallback<Void>) connection -> {
            connection.serverCommands().flushDb();
            return null;
        });
    }

    @AfterAll
    static void disconnectRedis() {
        if (connectionFactory != null) {
            connectionFactory.destroy();
        }
    }

    @Test
    void rotatesRefreshTokenAndRevokesEntireFamilyOnReplay() {
        AuthSessionProperties properties = new AuthSessionProperties();
        properties.setMode(AuthSessionProperties.SessionMode.COOKIE);
        properties.setRefreshTokenTtlDays(7);
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        @SuppressWarnings("unchecked")
        ObjectProvider<io.micrometer.core.instrument.MeterRegistry> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(meterRegistry);

        RefreshTokenSessionService service = new RefreshTokenSessionService(redisTemplate, properties, provider);

        Account account = new Account();
        account.setId(42L);
        account.setTenantId(7L);
        account.setUsername("bob");
        account.setRole("user");
        account.setAuthVersion(3L);

        // 1. Issue initial refresh token family
        RefreshTokenSessionService.IssuedRefreshSession issued = service.issueFamily(account, "/record-platform");
        String token1 = issued.rawToken();

        // 2. Cross-tenant rotation must fail without revoking or rotating
        RefreshTokenSessionService.RotationResult wrongTenant = service.rotate(token1, 99L, "/record-platform");
        assertThat(wrongTenant.status()).isEqualTo(RefreshTokenSessionService.RotationStatus.TENANT_MISMATCH);

        // 3. Legitimate rotation issues token2 and marks token1 as ROTATED
        RefreshTokenSessionService.RotationResult firstRotation = service.rotate(token1, 7L, "/record-platform");
        assertThat(firstRotation.isRotated()).isTrue();
        assertThat(firstRotation.familyId()).isEqualTo(issued.familyId());
        assertThat(firstRotation.rawToken()).isNotEqualTo(token1);
        String token2 = firstRotation.rawToken();

        // 4. Replaying already-rotated token1 triggers REUSE_DETECTED and wipes the entire family
        RefreshTokenSessionService.RotationResult replay = service.rotate(token1, 7L, "/record-platform");
        assertThat(replay.status()).isEqualTo(RefreshTokenSessionService.RotationStatus.REUSE_DETECTED);
        assertThat(meterRegistry.get("app.auth.refresh.reuse_detected").counter().count()).isEqualTo(1.0);

        // 5. Even the latest descendant token2 is now revoked and unusable
        RefreshTokenSessionService.RotationResult afterRevocation = service.rotate(token2, 7L, "/record-platform");
        assertThat(afterRevocation.isRotated()).isFalse();
    }
}
