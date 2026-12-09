package club.boyuan.official.web.authorization;

import club.boyuan.official.common.dto.ResponseMessage;
import club.boyuan.official.domain.organization.service.WorkbenchMembershipService;
import jakarta.servlet.http.HttpServletRequest;
import club.boyuan.official.integration.ratelimit.RateLimitCounter;
import java.util.Collections;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 网页 JWT 持有者显式决定设备授权；页面读取只生成账号绑定挑战。 */
@RestController
@RequestMapping("/api/cli/authorization")
@ConditionalOnProperty(prefix = "workbench.cli-auth", name = "enabled", havingValue = "true")
public final class WorkbenchCliAuthorizationController {
    private static final Logger log = LoggerFactory.getLogger(WorkbenchCliAuthorizationController.class);
    private final WorkbenchAuthorizationLifecycle lifecycle;
    private final WorkbenchMembershipService membership;
    private final WorkbenchCliProtocolProperties properties;
    private final RateLimitCounter counter;

    public WorkbenchCliAuthorizationController(WorkbenchAuthorizationLifecycle lifecycle,
            WorkbenchMembershipService membership, WorkbenchCliProtocolProperties properties, RateLimitCounter counter) {
        this.lifecycle = lifecycle;
        this.membership = membership;
        this.properties = properties;
        this.counter = counter;
    }

    /** 校验网页账号与实时资格后返回挑战，读取不会批准授权。 */
    @GetMapping("/context")
    public ResponseMessage<ApprovalContext> context(@RequestParam("user_code") String userCode,
            Authentication authentication, HttpServletRequest request) {
        requireOrigin(request);
        var account = requireAccount(authentication, request);
        var challenge = lifecycle.approvalContext(userCode, account.userId());
        return ResponseMessage.success(new ApprovalContext(challenge.userCode(), challenge.clientName(), "workbench",
                new Account(account.userId(), account.name()), challenge.expiresAt().toString(), challenge.challenge()));
    }

    /** 只有显式 approve 或 deny 能消费挑战并改变授权。 */
    @PostMapping("/decision")
    public ResponseMessage<DecisionResult> decision(@RequestBody DecisionRequest decision,
            Authentication authentication, HttpServletRequest request) {
        requireOrigin(request);
        var account = requireAccount(authentication, request);
        if (decision == null || !("approve".equals(decision.decision()) || "deny".equals(decision.decision()))) {
            throw new WorkbenchCliAuthorizationException(400, "授权决定必须为 approve 或 deny");
        }
        lifecycle.decide(decision.userCode(), decision.challenge(), account.userId(), authentication,
                "approve".equals(decision.decision()));
        return ResponseMessage.success(new DecisionResult(decision.userCode(), decision.decision()));
    }

    private WorkbenchMembershipService.AccessContext requireAccount(Authentication authentication, HttpServletRequest request) {
        // 服务凭据及 CLI 身份即使有管理员权限，也不能替代网页 JWT 的稳定账号标识。
        if (authentication == null || authentication.getClass() != UsernamePasswordAuthenticationToken.class
                || !authentication.isAuthenticated() || !(authentication.getPrincipal() instanceof String)
                || !(authentication.getDetails() instanceof Integer userId) || userId <= 0) {
            throw new WorkbenchCliAuthorizationException(401, "需要网页登录身份");
        }
        boolean allowed;
        try {
            allowed = counter.tryAcquire("cli-auth-browser-account", Integer.toString(userId), 10, 60);
        } catch (RuntimeException exception) {
            log.warn("浏览器授权限流不可用 requestId={} exceptionType={}",
                    request.getAttribute("workbench.cli.request_id"), exception.getClass().getName());
            throw new WorkbenchCliAuthorizationException(503, "授权服务暂时不可用");
        }
        if (!allowed) throw new WorkbenchCliAuthorizationException(429, "授权请求过于频繁");
        var account = membership.accessContext();
        if (!Integer.toString(userId).equals(account.userId())) {
            throw new WorkbenchCliAuthorizationException(401, "网页登录已失效");
        }
        if (!account.canAccess()) throw new WorkbenchCliAuthorizationException(403, "没有工作台访问权限");
        return account;
    }

    private void requireOrigin(HttpServletRequest request) {
        var origins = Collections.list(request.getHeaders("Origin"));
        // 浏览器同源 GET 可以省略 Origin；显式跨站头仍拒绝，决定请求始终要求 Origin。
        if (origins.isEmpty() && "GET".equals(request.getMethod())) {
            var sites = Collections.list(request.getHeaders("Sec-Fetch-Site"));
            if (sites.isEmpty() || (sites.size() == 1 && "same-origin".equals(sites.getFirst()))) return;
        }
        if (origins.size() != 1 || !properties.getVerificationOrigin().equals(origins.getFirst())) {
            throw new WorkbenchCliAuthorizationException(403, "授权页面来源无效");
        }
    }

    public record Account(String userId, String name) {}
    public record ApprovalContext(String userCode, String clientName, String scope, Account account,
            String expiresAt, String challenge) {}
    public record DecisionRequest(String userCode, String challenge, String decision) {}
    public record DecisionResult(String userCode, String decision) {}
}
