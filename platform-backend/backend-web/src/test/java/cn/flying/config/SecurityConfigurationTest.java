package cn.flying.config;

import cn.flying.common.constant.ResultEnum;
import cn.flying.common.util.JwtUtils;
import cn.flying.dao.dto.Account;
import cn.flying.service.AccountService;
import cn.flying.service.LoginSecurityService;
import cn.flying.service.auth.AuthorizationStateService;
import cn.flying.test.support.JwtTestSupport;
import com.auth0.jwt.JWT;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.userdetails.User;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Date;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * SecurityConfiguration 单元测试。
 */
class SecurityConfigurationTest {

    /** Keeps the shared controller-integration token aligned with mandatory production identity claims. */
    @Test
    void shouldGenerateCurrentAuthorizationClaimsForControllerIntegrationTests() {
        var token = JWT.decode(JwtTestSupport.generateToken());

        assertThat(token.getClaim("scope").asString()).isEqualTo("tenant");
        assertThat(token.getClaim("authVersion").asLong()).isZero();
        assertThat(token.getClaim("authorities").asList(String.class)).containsExactly("ROLE_user");
    }

    /**
     * 验证生产 context-path 下的登录请求仍会被识别为登录接口。
     */
    @Test
    void shouldRecognizeLoginRequestBehindContextPath() {
        SecurityConfiguration configuration = new SecurityConfiguration();
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/record-platform/api/v1/auth/login");
        request.setContextPath("/record-platform");
        request.setServletPath("/api/v1/auth/login");

        Boolean result = ReflectionTestUtils.invokeMethod(configuration, "isLoginRequest", request);

        assertTrue(Boolean.TRUE.equals(result));
    }

    /**
     * 验证非登录接口不会误触发登录失败计数逻辑。
     */
    @Test
    void shouldRejectNonLoginRequestBehindContextPath() {
        SecurityConfiguration configuration = new SecurityConfiguration();
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/record-platform/api/v1/files/quota");
        request.setContextPath("/record-platform");
        request.setServletPath("/api/v1/files/quota");

        Boolean result = ReflectionTestUtils.invokeMethod(configuration, "isLoginRequest", request);

        assertFalse(Boolean.TRUE.equals(result));
    }

    /**
     * 验证 Actuator health 不对外展示组件详情，避免跨租户健康计数泄露。
     */
    @Test
    void shouldDisableActuatorHealthDetails() throws Exception {
        String applicationYaml = Files.readString(Path.of("src/main/resources/application.yml"));

        assertTrue(applicationYaml.contains("show-details: never"));
        assertFalse(applicationYaml.contains("show-details: when-authorized"));
    }

    /**
     * 验证非 health 的 Actuator 管理端点仍要求管理员或监控员角色。
     */
    @Test
    void shouldRestrictActuatorInternalsToOperatorRoles() throws Exception {
        String securityConfiguration = Files.readString(Path.of("src/main/java/cn/flying/config/SecurityConfiguration.java"));

        assertTrue(securityConfiguration.contains(".requestMatchers(\"/actuator/**\").hasAnyRole("));
        assertTrue(securityConfiguration.contains("UserRole.ROLE_ADMINISTER.getRole()"));
        assertTrue(securityConfiguration.contains("UserRole.ROLE_MONITOR.getRole()"));
    }

    /**
     * 验证 Swagger/Knife4j 文档路由不再匿名公开。
     */
    @Test
    void shouldRestrictApiDocsToOperatorRoles() throws Exception {
        String securityConfiguration = Files.readString(Path.of("src/main/java/cn/flying/config/SecurityConfiguration.java"));

        assertFalse(securityConfiguration.contains(
                ".requestMatchers(\"/swagger-ui.html\", \"/swagger-ui/**\", \"/v3/api-docs/**\", \"/doc.html/**\",\"/webjars/**\",\"/favicon.ico\").permitAll()"
        ));
        assertTrue(securityConfiguration.contains("\"/doc.html\", \"/doc.html/**\", \"/webjars/**\").hasAnyRole("));
        assertTrue(securityConfiguration.contains("UserRole.ROLE_ADMINISTER.getRole()"));
        assertTrue(securityConfiguration.contains("UserRole.ROLE_MONITOR.getRole()"));
    }

    /**
     * 验证只公开 proof 的 GET 状态/公钥路径，导出和撤销仍落入认证规则。
     */
    @Test
    void shouldPermitOnlyPublicProofReadEndpoints() throws Exception {
        String securityConfiguration = Files.readString(Path.of("src/main/java/cn/flying/config/SecurityConfiguration.java"));

        assertTrue(securityConfiguration.contains(
                ".requestMatchers(HttpMethod.GET, \"/api/v1/public/proofs/*/status\").permitAll()"));
        assertTrue(securityConfiguration.contains(
                ".requestMatchers(HttpMethod.GET, \"/api/v1/public/proof-keys/*/versions/*\").permitAll()"));
        assertFalse(securityConfiguration.contains(
                ".requestMatchers(\"/api/v1/files/**\").permitAll()"));
    }

    /**
     * 验证公开分享只放行精确读取合同和公开 grant 消费 POST，近似前缀仍需认证。
     */
    @Test
    void shouldPermitOnlyExactPublicShareReadEndpoints() throws Exception {
        String securityConfiguration = Files.readString(Path.of("src/main/java/cn/flying/config/SecurityConfiguration.java"));

        assertTrue(securityConfiguration.contains(
                ".requestMatchers(HttpMethod.GET, \"/api/v1/shares/*/info\").permitAll()"));
        assertTrue(securityConfiguration.contains(
                ".requestMatchers(HttpMethod.GET, \"/api/v1/shares/*/files\").permitAll()"));
        assertTrue(securityConfiguration.contains(
                "\"/api/v1/public/shares/*/files/*/chunks\","));
        assertTrue(securityConfiguration.contains(
                "\"/api/v1/public/shares/*/files/*/decrypt-info\","));
        assertTrue(securityConfiguration.contains(
                "\"/api/v1/public/shares/*/files/*/download-metadata\").permitAll()"));
        assertTrue(securityConfiguration.contains(
                ".requestMatchers(HttpMethod.POST, \"/api/v1/public/key-grants/consume\").permitAll()"));
        assertFalse(securityConfiguration.contains(
                ".requestMatchers(HttpMethod.GET, \"/api/v1/public/shares/**\").permitAll()"));
        assertFalse(securityConfiguration.contains(
                ".requestMatchers(\"/api/v1/public/shares/**\").permitAll()"));
    }

    /** Keeps invitation acceptance anonymous only for the exact POST operation. */
    @Test
    void shouldPermitOnlyExactPublicInvitationPost() throws Exception {
        String securityConfiguration = Files.readString(
                Path.of("src/main/java/cn/flying/config/SecurityConfiguration.java"));

        assertTrue(securityConfiguration.contains(
                ".requestMatchers(HttpMethod.POST, \"/api/v1/public/invitations/accept\").permitAll()"));
        assertFalse(securityConfiguration.contains(
                "\"/api/v1/public/invitations/accept\",\n                                \"/error\""));
        assertFalse(securityConfiguration.contains(
                ".requestMatchers(\"/api/v1/public/invitations/**\").permitAll()"));
    }

    /**
     * 验证接口文档端点只对管理员与监控角色开放（knife4j 已随 Boot 4 移除，改由 springdoc + 安全规则守护）。
     */
    @Test
    void shouldRestrictApiDocumentationToPrivilegedRoles() throws Exception {
        String securityConfiguration = Files.readString(
                Path.of("src/main/java/cn/flying/config/SecurityConfiguration.java"));
        int docMatcherIndex = securityConfiguration.indexOf("/swagger-ui.html");
        assertTrue(docMatcherIndex > 0, "文档端点必须显式声明授权规则");

        String docMatcherTail = securityConfiguration.substring(
                docMatcherIndex, Math.min(securityConfiguration.length(), docMatcherIndex + 400));
        assertTrue(docMatcherTail.contains("hasAnyRole("), "文档端点必须绑定角色限制");
        assertFalse(docMatcherTail.contains("permitAll()"), "文档端点不得匿名放行");
    }

    /**
     * 验证容器不预处理转发头，并由公共限流解析器独占可信代理配置。
     */
    @Test
    void shouldDisableContainerForwardedHeaderRewriting() throws Exception {
        String applicationYaml = Files.readString(Path.of("src/main/resources/application.yml"));

        assertTrue(applicationYaml.contains("forward-headers-strategy: none"));
        assertTrue(applicationYaml.contains("trusted-proxies: ${RATE_LIMIT_TRUSTED_PROXY_CIDRS:}"));
        assertFalse(applicationYaml.contains("forward-headers-strategy: native"));
        assertFalse(applicationYaml.contains("forward-headers-strategy: framework"));
    }

    /** Keeps platform identity and its password-file bootstrap explicitly disabled by default. */
    @Test
    void shouldDefaultPlatformIdentityAndBootstrapToDisabled() throws Exception {
        String applicationYaml = Files.readString(Path.of("src/main/resources/application.yml"));

        assertTrue(applicationYaml.contains("enabled: ${PLATFORM_IDENTITY_ENABLED:false}"));
        assertTrue(applicationYaml.contains("enabled: ${PLATFORM_BOOTSTRAP_ENABLED:false}"));
        assertTrue(applicationYaml.contains("password-file: ${PLATFORM_BOOTSTRAP_PASSWORD_FILE:}"));
        assertFalse(applicationYaml.contains("platform-admin-password"));
    }

    /** Places the platform route family before the tenant catch-all and keeps both role sets disjoint. */
    @Test
    void shouldSeparatePlatformAndTenantRouteFamilies() throws Exception {
        String source = Files.readString(Path.of("src/main/java/cn/flying/config/SecurityConfiguration.java"));
        int platformMatcher = source.indexOf(".requestMatchers(\"/api/v1/platform/**\")");
        int tenantCatchAll = source.indexOf(".anyRequest().hasAnyRole(");

        assertTrue(platformMatcher > 0);
        assertTrue(tenantCatchAll > platformMatcher);
        String tenantRule = source.substring(tenantCatchAll, source.indexOf(")\n                )", tenantCatchAll));
        assertFalse(tenantRule.contains("ROLE_PLATFORM_ADMIN"));
    }

    /** Login fails closed when current authorization state is stale or unavailable. */
    @Test
    void shouldFailClosedBeforeIssuingLoginToken() throws Exception {
        SecurityConfiguration configuration = new SecurityConfiguration();
        AccountService accountService = mock(AccountService.class);
        AuthorizationStateService authorizationStateService = mock(AuthorizationStateService.class);
        LoginSecurityService loginSecurityService = mock(LoginSecurityService.class);
        JwtUtils jwtUtils = mock(JwtUtils.class);
        ReflectionTestUtils.setField(configuration, "service", accountService);
        ReflectionTestUtils.setField(configuration, "authorizationStateService", authorizationStateService);
        ReflectionTestUtils.setField(configuration, "loginSecurityService", loginSecurityService);
        ReflectionTestUtils.setField(configuration, "utils", jwtUtils);
        Account account = new Account();
        account.setId(1L);
        account.setTenantId(1L);
        account.setUsername("operator");
        account.setRole("user");
        account.setAuthVersion(0L);
        when(accountService.findAccountByNameOrEmail("operator")).thenReturn(account);
        when(authorizationStateService.isLoginAuthorized(account))
                .thenReturn(false)
                .thenThrow(new IllegalStateException("redis unavailable"))
                .thenReturn(true, true);
        when(jwtUtils.createJwt(any(), eq("operator"), eq(1L), eq(1L), eq(0L)))
                .thenReturn(null, "jwt-token");
        when(jwtUtils.expireTime()).thenReturn(new Date(1700000000000L));
        Authentication authentication = mock(Authentication.class);
        when(authentication.getPrincipal()).thenReturn(User.withUsername("operator")
                .password("unused")
                .roles("user")
                .build());

        MockHttpServletResponse staleResponse = invokeLoginSuccess(configuration, authentication);
        MockHttpServletResponse unavailableResponse = invokeLoginSuccess(configuration, authentication);
        MockHttpServletResponse rateLimitedResponse = invokeLoginSuccess(configuration, authentication);
        MockHttpServletResponse successResponse = invokeLoginSuccess(configuration, authentication);

        assertThat(staleResponse.getContentAsString()).contains("\"code\":" + ResultEnum.USER_LOGIN_ERROR.getCode());
        assertThat(unavailableResponse.getContentAsString())
                .contains("\"code\":" + ResultEnum.SERVICE_UNAVAILABLE.getCode());
        assertThat(rateLimitedResponse.getContentAsString())
                .contains("\"code\":" + ResultEnum.PERMISSION_LIMIT.getCode());
        assertThat(successResponse.getContentAsString())
                .contains("\"code\":" + ResultEnum.SUCCESS.getCode())
                .contains("\"token\":\"jwt-token\"")
                .contains("\"scope\":\"tenant\"");
        verify(accountService).recordSuccessfulLogin(account);
    }

    /** Verifies login sets HttpOnly refresh cookie and logout revokes family and clears cookie. */
    @Test
    void shouldIssueAndClearRefreshCookieOnLoginAndLogout() throws Exception {
        SecurityConfiguration configuration = new SecurityConfiguration();
        AccountService accountService = mock(AccountService.class);
        AuthorizationStateService authorizationStateService = mock(AuthorizationStateService.class);
        LoginSecurityService loginSecurityService = mock(LoginSecurityService.class);
        JwtUtils jwtUtils = mock(JwtUtils.class);
        cn.flying.service.auth.RefreshTokenSessionService refreshService =
                mock(cn.flying.service.auth.RefreshTokenSessionService.class);
        ReflectionTestUtils.setField(configuration, "service", accountService);
        ReflectionTestUtils.setField(configuration, "authorizationStateService", authorizationStateService);
        ReflectionTestUtils.setField(configuration, "loginSecurityService", loginSecurityService);
        ReflectionTestUtils.setField(configuration, "utils", jwtUtils);
        ReflectionTestUtils.setField(configuration, "refreshTokenSessionService", refreshService);

        Account account = new Account();
        account.setId(1L);
        account.setTenantId(1L);
        account.setUsername("operator");
        account.setRole("user");
        account.setAuthVersion(0L);
        when(accountService.findAccountByNameOrEmail("operator")).thenReturn(account);
        when(authorizationStateService.isLoginAuthorized(account)).thenReturn(true);
        when(refreshService.isCookieSessionEnabled()).thenReturn(true);
        when(refreshService.accessTokenTtl()).thenReturn(java.time.Duration.ofMinutes(15));
        Date shortExp = new Date(1700000900000L);
        when(jwtUtils.expireTime(java.time.Duration.ofMinutes(15))).thenReturn(shortExp);
        when(jwtUtils.createAccessJwt(1L, 1L, "operator", "user", 0L, shortExp)).thenReturn("short-jwt");
        org.springframework.http.ResponseCookie issuedCookie =
                org.springframework.http.ResponseCookie.from("rp_refresh_token", "refresh-1")
                        .httpOnly(true).sameSite("Lax").path("/record-platform/api/v1/auth").build();
        when(refreshService.issueFamily(account, "/record-platform")).thenReturn(
                new cn.flying.service.auth.RefreshTokenSessionService.IssuedRefreshSession("fam-1", "refresh-1", issuedCookie));

        Authentication authentication = mock(Authentication.class);
        when(authentication.getPrincipal()).thenReturn(User.withUsername("operator")
                .password("unused").roles("user").build());
        MockHttpServletRequest loginReq = new MockHttpServletRequest();
        loginReq.setContextPath("/record-platform");
        MockHttpServletResponse loginResp = new MockHttpServletResponse();
        ReflectionTestUtils.invokeMethod(
                configuration, "handleLoginSuccess", "operator", authentication, loginResp.getWriter(), loginReq, loginResp);

        assertThat(loginResp.getContentAsString()).contains("\"token\":\"short-jwt\"");
        assertThat(loginResp.getHeader("Set-Cookie")).contains("rp_refresh_token=refresh-1").contains("HttpOnly");

        MockHttpServletRequest logoutReq = new MockHttpServletRequest();
        logoutReq.setContextPath("/record-platform");
        logoutReq.setCookies(new jakarta.servlet.http.Cookie("rp_refresh_token", "refresh-1"));
        MockHttpServletResponse logoutResp = new MockHttpServletResponse();
        when(refreshService.cookieName()).thenReturn("rp_refresh_token");
        when(refreshService.revokeByRawToken("refresh-1")).thenReturn(true);
        when(refreshService.buildClearCookie("/record-platform")).thenReturn(
                org.springframework.http.ResponseCookie.from("rp_refresh_token", "")
                        .httpOnly(true).maxAge(java.time.Duration.ZERO).path("/record-platform/api/v1/auth").build());

        ReflectionTestUtils.invokeMethod(configuration, "onLogoutSuccess", logoutReq, logoutResp, authentication);
        assertThat(logoutResp.getContentAsString()).contains("\"code\":" + ResultEnum.SUCCESS.getCode());
        assertThat(logoutResp.getHeader("Set-Cookie")).contains("Max-Age=0");

        // Fail closed with 503 when refresh family issuance or revocation throws
        when(refreshService.issueFamily(account, "/record-platform"))
                .thenThrow(new IllegalStateException("redis down"));
        MockHttpServletResponse failedLoginResp = new MockHttpServletResponse();
        ReflectionTestUtils.invokeMethod(
                configuration, "handleLoginSuccess", "operator", authentication, failedLoginResp.getWriter(), loginReq, failedLoginResp);
        assertThat(failedLoginResp.getStatus()).isEqualTo(503);
        assertThat(failedLoginResp.getContentAsString()).contains("\"code\":" + ResultEnum.SERVICE_UNAVAILABLE.getCode());

        MockHttpServletRequest headerLogoutReq = new MockHttpServletRequest();
        headerLogoutReq.setContextPath("/record-platform");
        headerLogoutReq.addHeader("Cookie", "rp_refresh_token=refresh-err");
        when(refreshService.extractRefreshCookieHeader("rp_refresh_token=refresh-err")).thenReturn("refresh-err");
        when(refreshService.revokeByRawToken("refresh-err")).thenThrow(new IllegalStateException("redis down"));
        MockHttpServletResponse failedLogoutResp = new MockHttpServletResponse();
        ReflectionTestUtils.invokeMethod(configuration, "onLogoutSuccess", headerLogoutReq, failedLogoutResp, authentication);
        assertThat(failedLogoutResp.getStatus()).isEqualTo(503);
        assertThat(failedLogoutResp.getContentAsString()).contains("\"code\":" + ResultEnum.SERVICE_UNAVAILABLE.getCode());

        // Logout with neither valid JWT nor refresh cookie returns expired token error
        MockHttpServletRequest emptyLogoutReq = new MockHttpServletRequest();
        emptyLogoutReq.setContextPath("/record-platform");
        when(refreshService.extractRefreshCookieHeader(null)).thenReturn(null);
        MockHttpServletResponse emptyLogoutResp = new MockHttpServletResponse();
        ReflectionTestUtils.invokeMethod(configuration, "onLogoutSuccess", emptyLogoutReq, emptyLogoutResp, authentication);
        assertThat(emptyLogoutResp.getContentAsString())
                .contains("\"code\":" + ResultEnum.PERMISSION_TOKEN_EXPIRED.getCode());
    }

    /** Invokes the private login-success handler with a writable mock servlet response. */
    private MockHttpServletResponse invokeLoginSuccess(
            SecurityConfiguration configuration,
            Authentication authentication) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest();
        MockHttpServletResponse response = new MockHttpServletResponse();
        ReflectionTestUtils.invokeMethod(
                configuration,
                "handleLoginSuccess",
                "operator",
                authentication,
                response.getWriter(),
                request);
        return response;
    }
}
