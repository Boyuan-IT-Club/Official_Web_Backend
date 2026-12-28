package club.boyuan.official.web.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;

/**
 * 服务间调用鉴权：协同服务（Hocuspocus）回写评价、拉取播种数据时不持有用户 JWT，
 * 改用共享的服务令牌走 {@code /api/internal/**}。
 * <p>
 * 该过滤器只认 {@code /api/internal/} 前缀，令牌未配置或不匹配时不设置任何认证信息，
 * 请求随后会被 Spring Security 以 401 拒绝——即失败时收紧而非放行。
 *
 * @author dhy
 */
@Component
public class ServiceTokenAuthenticationFilter extends OncePerRequestFilter {

    private static final Logger logger = LoggerFactory.getLogger(ServiceTokenAuthenticationFilter.class);

    /** 内部服务接口前缀 */
    public static final String INTERNAL_PATH_PREFIX = "/api/internal/";

    /** 服务令牌请求头 */
    public static final String SERVICE_TOKEN_HEADER = "X-Service-Token";

    /** 通过校验后授予的角色，配合 @PreAuthorize("hasRole('INTERNAL_SERVICE')") 使用 */
    public static final String INTERNAL_SERVICE_ROLE = "ROLE_INTERNAL_SERVICE";

    @Value("${collab.service-token:}")
    private String serviceToken;

    /** 工作台目录与成员对账。只对 /api/internal/workbench/ 有效，不能打开面试协同接口。 */
    @Value("${workbench.directory-token:${WORKBENCH_DIRECTORY_TOKEN:}}")
    private String directoryToken;

    public enum StoragePrincipal { EVALUATION }

    @Value("${evaluation.snapshot-service-token:}")
    private String snapshotToken;

    @Value("${official.auth.sso.introspect-service-token:}")
    private String authIntrospectToken;

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (!request.getRequestURI().startsWith(INTERNAL_PATH_PREFIX)) {
            chain.doFilter(request, response);
            return;
        }

        String presented = request.getHeader(SERVICE_TOKEN_HEADER);
        String path = request.getRequestURI();
        if (path.startsWith("/api/internal/evaluation/boards/") || path.equals("/api/internal/evaluation/materialization/pending")) {
            if (snapshotToken == null || snapshotToken.isBlank() || presented == null
                    || !constantTimeEquals(snapshotToken, presented) || request.getHeader("Authorization") != null) {
                response.sendError(HttpServletResponse.SC_UNAUTHORIZED);
                return;
            }
            SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                    StoragePrincipal.EVALUATION, null, List.of(new SimpleGrantedAuthority("EVALUATION_SNAPSHOTS"))));
            chain.doFilter(request, response);
            return;
        }
        if (path.startsWith("/api/internal/auth/")) {
            if (authIntrospectToken == null || authIntrospectToken.isBlank() || presented == null
                    || !constantTimeEquals(authIntrospectToken, presented)) {
                response.sendError(HttpServletResponse.SC_UNAUTHORIZED);
                return;
            }
            SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                    "auth-introspect-service", null, List.of(new SimpleGrantedAuthority("AUTH_SESSION_INTROSPECT"))));
            chain.doFilter(request, response);
            return;
        }
        boolean directory = request.getRequestURI().startsWith("/api/internal/workbench/");
        String expected = directory ? directoryToken : serviceToken;
        String authority = directory ? "WORKBENCH_DIRECTORY" : INTERNAL_SERVICE_ROLE;
        String principal = directory ? "workbench-directory" : "collab-service";
        if (expected == null || expected.isBlank()) {
            logger.warn("收到内部接口请求 {} 但未配置对应的服务凭据，已拒绝", request.getRequestURI());
        } else if (presented != null && constantTimeEquals(expected, presented)) {
            UsernamePasswordAuthenticationToken authentication = new UsernamePasswordAuthenticationToken(
                    principal, null, List.of(new SimpleGrantedAuthority(authority)));
            SecurityContextHolder.getContext().setAuthentication(authentication);
        } else {
            logger.warn("内部接口 {} 的服务令牌校验失败，来源 {}", request.getRequestURI(), request.getRemoteAddr());
        }

        chain.doFilter(request, response);
    }

    /**
     * 定长时间比较，避免通过响应耗时逐字节猜测令牌。
     */
    private boolean constantTimeEquals(String expected, String presented) {
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                presented.getBytes(StandardCharsets.UTF_8));
    }
}
