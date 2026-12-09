package club.boyuan.official.web.security;

import club.boyuan.official.domain.organization.service.WorkbenchMembershipService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.authorization.JdbcOAuth2AuthorizationService;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClientRepository;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/** 仅装配默认关闭的 CLI 资源认证，不发布授权协议端点或授权存储 bean。 */
@Configuration
@ConfigurationProperties(prefix = "workbench.cli-auth")
public class WorkbenchCliSecurityConfiguration implements WebMvcConfigurer {
    private boolean enabled;

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }

    @Bean
    WorkbenchCliAuthenticationFilter workbenchCliAuthenticationFilter(
            ObjectProvider<JdbcOAuth2AuthorizationService> authorizations,
            ObjectProvider<RegisteredClientRepository> clients, WorkbenchMembershipService membership) {
        return new WorkbenchCliAuthenticationFilter(this, authorizations, clients, membership);
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        // FORWARD 不一定重入安全链，因此在每次 MVC 分派前再次检查 CLI 用途。
        registry.addInterceptor(new HandlerInterceptor() {
            @Override
            public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
                    throws java.io.IOException {
                if (SecurityContextHolder.getContext().getAuthentication() instanceof WorkbenchCliAuthentication
                        && !WorkbenchCliRequestPolicy.allows(request)) {
                    WorkbenchCliResponses.reject(response, HttpServletResponse.SC_FORBIDDEN);
                    return false;
                }
                return true;
            }
        });
    }
}
