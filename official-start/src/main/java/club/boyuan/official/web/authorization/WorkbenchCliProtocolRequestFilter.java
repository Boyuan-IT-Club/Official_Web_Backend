package club.boyuan.official.web.authorization;

import club.boyuan.official.integration.ratelimit.RateLimitCounter;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.filter.OncePerRequestFilter;

/** 新授权端点的请求元数据与集群限流；在认证前执行以覆盖匿名失败响应。 */
public final class WorkbenchCliProtocolRequestFilter extends OncePerRequestFilter {
    private static final Logger logger = LoggerFactory.getLogger(WorkbenchCliProtocolRequestFilter.class);
    public static final String REQUEST_ID_ATTRIBUTE = "workbench.cli.request_id";
    private static final Set<String> PATHS = Set.of("/oauth2/device_authorization", "/oauth2/token", "/oauth2/revoke",
            "/api/cli/authorization/context", "/api/cli/authorization/decision");
    private final RateLimitCounter counter;
    private final ObjectMapper json = new ObjectMapper();

    public WorkbenchCliProtocolRequestFilter(RateLimitCounter counter) { this.counter = counter; }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !PATHS.contains(request.getRequestURI().substring(request.getContextPath().length()));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String supplied = request.getHeader("X-Request-Id");
        String id = supplied != null && supplied.matches("[A-Za-z0-9_-]{32,128}")
                && java.util.Collections.list(request.getHeaders("X-Request-Id")).size() == 1
                ? supplied : UUID.randomUUID().toString();
        request.setAttribute(REQUEST_ID_ATTRIBUTE, id);
        response.setHeader("X-Request-Id", id);
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("Pragma", "no-cache");
        response.setHeader("X-Frame-Options", "DENY");
        String path = request.getRequestURI().substring(request.getContextPath().length());
        boolean browser = path.startsWith("/api/");
        int limit = browser ? 30 : (path.endsWith("device_authorization") ? 10 : 120);
        boolean allowed;
        try {
            allowed = counter.tryAcquire("cli-auth-ip-" + path, request.getRemoteAddr(), limit, 60);
        } catch (RuntimeException failure) {
            logger.error("CLI authorization counter unavailable requestId={}, exceptionType={}",
                    id, failure.getClass().getName());
            reject(request, response, browser, 503, "temporarily_unavailable");
            return;
        }
        if (!allowed) {
            response.setHeader("Retry-After", "60");
            reject(request, response, browser, 429, "slow_down");
            return;
        }
        chain.doFilter(request, response);
    }

    private void reject(HttpServletRequest request, HttpServletResponse response, boolean browser,
                        int status, String error) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json;charset=UTF-8");
        String id = (String) request.getAttribute(REQUEST_ID_ATTRIBUTE);
        if (browser) {
            var body = new java.util.LinkedHashMap<String, Object>();
            body.put("code", status == 429 ? 4805 : 4806);
            body.put("message", "Authorization request unavailable");
            body.put("data", null);
            body.put("requestId", id);
            json.writeValue(response.getWriter(), body);
        } else {
            json.writeValue(response.getWriter(), Map.of("error", error, "requestId", id));
        }
    }
}
