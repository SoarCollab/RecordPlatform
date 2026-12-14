package cn.flying.controller;

import cn.flying.common.annotation.OperationLog;
import cn.flying.common.constant.Result;
import cn.flying.common.constant.ResultEnum;
import cn.flying.common.util.Const;
import cn.flying.common.util.ControllerUtils;
import cn.flying.common.util.JwtUtils;
import cn.flying.dao.vo.auth.AuthCapabilitiesVO;
import cn.flying.dao.vo.auth.ConfirmResetVO;
import cn.flying.dao.vo.auth.EmailRegisterVO;
import cn.flying.dao.vo.auth.EmailResetVO;
import cn.flying.dao.vo.auth.RefreshTokenVO;
import cn.flying.dao.vo.auth.SseTokenVO;
import cn.flying.service.AccountService;
import cn.flying.service.auth.AuthorizationStateService;
import cn.flying.service.auth.RefreshTokenSessionService;
import cn.flying.service.auth.extension.AuthExtensionRegistry;
import com.auth0.jwt.interfaces.DecodedJWT;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.Pattern;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Date;

/**
 * 用于验证相关Controller包含用户的注册、重置密码等操作
 */
@Validated
@RestController
@RequestMapping("/api/v1/auth")
@Tag(name = "登录校验相关", description = "包括用户登录、注册、验证码请求等操作。")


@RequiredArgsConstructor
public class AuthorizeController {

    private final AccountService accountService;
    private final ControllerUtils utils;
    private final JwtUtils jwtUtils;
    private final AuthorizationStateService authorizationStateService;
    private final RefreshTokenSessionService refreshTokenSessionService;
    private final AuthExtensionRegistry authExtensionRegistry;

    /**
     * 查询当前租户可用的会话策略与扩展认证能力（Passkey / OIDC）。
     *
     * @param request 当前请求
     * @return 认证能力描述
     */
    @GetMapping("/capabilities")
    @Operation(summary = "获取认证与扩展能力")
    public Result<AuthCapabilitiesVO> getAuthCapabilities(HttpServletRequest request) {
        Long tenantId = (Long) request.getAttribute(Const.ATTR_TENANT_ID);
        return Result.success(authExtensionRegistry.describeCapabilities(tenantId));
    }

    /**
     * 请求邮件验证码（REST 新路径）。
     *
     * @param email   请求邮箱
     * @param type    验证码类型
     * @param request 当前请求
     * @return 处理结果
     */
    @OperationLog(module = "登录校验模块", operationType = "新增", description = "createVerificationCode")
    @PostMapping("/verification-codes")
    @Operation(summary = "请求邮件验证码（REST）")
    public Result<String> createVerificationCode(@RequestParam @Email String email,
                                                 @Schema(description = "类型 (register -> 注册 | reset -> 重置密码 | modify -> 修改密码 )")
                                                 @RequestParam @Pattern(regexp = "(register|reset|modify)") String type,
                                                 HttpServletRequest request) {
        return utils.messageHandle(() ->
                accountService.registerEmailVerifyCode(type, String.valueOf(email), request.getRemoteAddr()));
    }

    /**
     * 进行用户注册操作，需要先请求邮件验证码
     * @param vo 注册信息
     * @return 是否注册成功
     */
    @PostMapping("/register")
    @Operation(summary = "用户注册操作")
    @OperationLog(module = "登录校验模块", operationType = "提交", description = "用户注册操作")
    public Result<String> register(@RequestBody @Valid EmailRegisterVO vo){
        return utils.messageHandle(() ->
                accountService.registerEmailAccount(vo));
    }

    /**
     * 执行密码重置确认（REST 新路径）。
     *
     * @param vo 重置确认参数
     * @return 操作结果
     */
    @OperationLog(module = "登录校验模块", operationType = "新增", description = "confirmPasswordReset", saveRequestData = false)
    @PostMapping("/password-resets/confirm")
    @Operation(summary = "密码重置确认（REST）")
    public Result<String> confirmPasswordReset(@RequestBody @Valid ConfirmResetVO vo) {
        return utils.messageHandle(() -> accountService.resetConfirm(vo));
    }

    /**
     * 执行密码重置（REST 新路径）。
     *
     * @param vo 密码重置信息
     * @return 操作结果
     */
    @OperationLog(module = "登录校验模块", operationType = "修改", description = "updatePasswordByReset", saveRequestData = false)
    @PutMapping("/password-resets")
    @Operation(summary = "密码重置操作（REST）")
    public Result<String> updatePasswordByReset(@RequestBody @Valid EmailResetVO vo) {
        return utils.messageHandle(() ->
                accountService.resetEmailAccountPassword(vo));
    }

    /**
     * 刷新访问令牌（REST 新路径）。
     * 优先校验并轮换 HttpOnly Refresh Cookie；未携带 Cookie 且处于兼容模式时回退至 Bearer 刷新。
     *
     * @param request  当前请求
     * @param response 当前响应
     * @return 新令牌信息
     */
    @OperationLog(module = "登录校验模块", operationType = "新增", description = "refreshAccessToken")
    @PostMapping("/tokens/refresh")
    @Operation(summary = "刷新访问令牌（REST）")
    public Result<RefreshTokenVO> refreshAccessToken(HttpServletRequest request, HttpServletResponse response) {
        if (refreshTokenSessionService.isCookieSessionEnabled()) {
            String rawRefreshCookie = extractRefreshCookie(request);
            if (rawRefreshCookie != null) {
                return refreshByCookie(rawRefreshCookie, request, response);
            }
            if (!refreshTokenSessionService.isLegacyBearerRefreshAllowed()) {
                response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
                return Result.error(ResultEnum.PERMISSION_TOKEN_EXPIRED, null);
            }
        }
        return refreshByLegacyBearer(request, response);
    }

    private String extractRefreshCookie(HttpServletRequest request) {
        if (request == null) {
            return null;
        }
        Cookie[] cookies = request.getCookies();
        String cookieName = refreshTokenSessionService.cookieName();
        if (cookies != null && cookieName != null) {
            for (Cookie cookie : cookies) {
                if (cookie != null && cookieName.equals(cookie.getName())
                        && cookie.getValue() != null && !cookie.getValue().isBlank()) {
                    return cookie.getValue().trim();
                }
            }
        }
        return refreshTokenSessionService.extractRefreshCookieHeader(request.getHeader(HttpHeaders.COOKIE));
    }

    private Result<RefreshTokenVO> refreshByCookie(
            String rawRefreshCookie,
            HttpServletRequest request,
            HttpServletResponse response) {
        Long requestTenantId = (Long) request.getAttribute(Const.ATTR_TENANT_ID);
        RefreshTokenSessionService.RotationResult rotation;
        try {
            rotation = refreshTokenSessionService.rotate(
                    rawRefreshCookie, requestTenantId, request.getContextPath());
        } catch (RuntimeException exception) {
            response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
            return Result.error(ResultEnum.SERVICE_UNAVAILABLE, null);
        }

        if (!rotation.isRotated()) {
            response.addHeader(
                    HttpHeaders.SET_COOKIE,
                    refreshTokenSessionService.buildClearCookie(request.getContextPath()).toString());
            response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            return Result.error(ResultEnum.PERMISSION_TOKEN_EXPIRED, null);
        }

        try {
            if (!authorizationStateService.isTokenAuthorized(
                    rotation.userId(),
                    rotation.tenantId(),
                    rotation.role(),
                    rotation.scope(),
                    rotation.authVersion())) {
                refreshTokenSessionService.revokeFamily(rotation.familyId());
                response.addHeader(
                        HttpHeaders.SET_COOKIE,
                        refreshTokenSessionService.buildClearCookie(request.getContextPath()).toString());
                response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
                return Result.error(ResultEnum.PERMISSION_TOKEN_EXPIRED, null);
            }
        } catch (RuntimeException exception) {
            // Preserve the rotated cookie so retrying after transient state failure does not trigger reuse revocation.
            response.addHeader(HttpHeaders.SET_COOKIE, rotation.cookie().toString());
            response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
            return Result.error(ResultEnum.SERVICE_UNAVAILABLE, null);
        }

        // Old refresh token has been rotated; always emit the replacement cookie before minting access JWT.
        response.addHeader(HttpHeaders.SET_COOKIE, rotation.cookie().toString());

        Date accessExpire = jwtUtils.expireTime(refreshTokenSessionService.accessTokenTtl());
        String newAccessToken;
        try {
            newAccessToken = jwtUtils.createAccessJwt(
                    rotation.userId(),
                    rotation.tenantId(),
                    rotation.username(),
                    rotation.role(),
                    rotation.authVersion(),
                    accessExpire);
        } catch (RuntimeException exception) {
            response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
            return Result.error(ResultEnum.SERVICE_UNAVAILABLE, null);
        }

        if (newAccessToken == null) {
            response.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
            return Result.error(ResultEnum.PERMISSION_LIMIT, null);
        }

        return Result.success(new RefreshTokenVO(newAccessToken, accessExpire));
    }

    private Result<RefreshTokenVO> refreshByLegacyBearer(HttpServletRequest request, HttpServletResponse response) {
        String headerToken = request.getHeader("Authorization");
        DecodedJWT decoded = jwtUtils.resolveJwt(headerToken);
        if (decoded == null) {
            response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            return Result.error(ResultEnum.PERMISSION_TOKEN_EXPIRED, null);
        }
        try {
            if (!authorizationStateService.isTokenAuthorized(
                    jwtUtils.toId(decoded),
                    jwtUtils.toTenantId(decoded),
                    jwtUtils.toRole(decoded),
                    jwtUtils.toScope(decoded),
                    jwtUtils.toAuthVersion(decoded))) {
                response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
                return Result.error(ResultEnum.PERMISSION_TOKEN_EXPIRED, null);
            }
        } catch (RuntimeException exception) {
            response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
            return Result.error(ResultEnum.SERVICE_UNAVAILABLE, null);
        }
        String newToken;
        try {
            newToken = jwtUtils.refreshJwt(headerToken);
        } catch (RuntimeException exception) {
            response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
            return Result.error(ResultEnum.SERVICE_UNAVAILABLE, null);
        }
        if (newToken == null) {
            response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            return Result.error(ResultEnum.PERMISSION_TOKEN_EXPIRED, null);
        }
        return Result.success(new RefreshTokenVO(newToken, jwtUtils.expireTime()));
    }

    /**
     * 获取 SSE 短期令牌（REST 新路径）。
     *
     * @param request 当前请求
     * @return SSE 短期令牌
     */
    @OperationLog(module = "登录校验模块", operationType = "新增", description = "issueSseToken")
    @PostMapping("/tokens/sse")
    @Operation(summary = "获取SSE短期令牌（REST）")
    public Result<SseTokenVO> issueSseToken(HttpServletRequest request) {
        Long userId = (Long) request.getAttribute(Const.ATTR_USER_ID);
        Long tenantId = (Long) request.getAttribute(Const.ATTR_TENANT_ID);
        String role = (String) request.getAttribute(Const.ATTR_USER_ROLE);
        Long authVersion = (Long) request.getAttribute(Const.ATTR_AUTH_VERSION);

        String sseToken = jwtUtils.createSseToken(userId, tenantId, role, authVersion);
        return Result.success(new SseTokenVO(sseToken, Const.SSE_TOKEN_TTL));
    }

}
