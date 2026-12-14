package cn.flying.dao.vo.auth;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.util.List;

/**
 * Authentication capability discovery response exposed to frontend clients.
 */
@Setter
@Getter
@NoArgsConstructor
@AllArgsConstructor
@Schema(description = "认证会话与扩展能力发现响应")
public class AuthCapabilitiesVO {

    @Schema(description = "会话刷新模式：DUAL / COOKIE / LEGACY")
    private String sessionMode;

    @Schema(description = "是否启用 HttpOnly Refresh Cookie 轮换")
    private boolean refreshCookieEnabled;

    @Schema(description = "是否启用 Passkey / WebAuthn 登录能力")
    private boolean passkeyEnabled;

    @Schema(description = "是否启用租户 OIDC 联邦登录能力")
    private boolean oidcEnabled;

    @Schema(description = "当前租户可用的 OIDC 提供方列表")
    private List<OidcProviderSummary> oidcProviders;

    /**
     * Public summary of an enabled tenant OIDC identity provider.
     */
    @Setter
    @Getter
    @NoArgsConstructor
    @AllArgsConstructor
    @Schema(description = "OIDC 身份提供方摘要")
    public static class OidcProviderSummary {

        @Schema(description = "提供方标识")
        private String providerId;

        @Schema(description = "展示名称")
        private String displayName;

        @Schema(description = "授权入口 URL")
        private String authorizationEndpoint;
    }
}
