package club.boyuan.official.web.security;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 统一登录（跨子域 SSO）配置。
 * 生产环境设置 cookieDomain=.boyuan.club、cookieSecure=true；
 * 本机联调留空 cookieDomain（host-only localhost 跨端口共享）、cookieSecure=false。
 */
@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "official.auth.sso")
public class SsoAuthProperties {

    private String cookieName = "boyuan_sso_sid";

    private String cookieDomain = "";

    private boolean cookieSecure = false;

    private String cookieSameSite = "Lax";

    private String cookiePath = "/api/auth";

    private long sessionTtlMs = 86400000L;

    /**
     * 受信任的业务 Origin 白名单，用于校验 /api/auth/session/exchange 与 /api/auth/logout 的 Origin 头。
     * 支持精确 Origin 以及末尾端口通配符（如 http://localhost:*）。
     */
    private List<String> trustedOrigins = new ArrayList<>(List.of(
            "https://official.boyuan.club",
            "https://admin.boyuan.club",
            "https://workbench.boyuan.club",
            "https://ops.boyuan.club",
            "http://localhost:*"
    ));

    /**
     * 供非 SPA 内部服务（如服务端渲染的运维台）调用 /api/internal/auth/session/introspect 的专用服务令牌。
     */
    private String introspectServiceToken = "";
}
