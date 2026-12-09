package club.boyuan.official.web.authorization;

import club.boyuan.official.domain.organization.error.WorkbenchMembershipException;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.bind.ServletRequestBindingException;
import org.springframework.http.converter.HttpMessageNotReadableException;

/** 浏览器授权错误保持官网 JSON 形式，并关联前置过滤器生成的请求标识。 */
@Order(Ordered.HIGHEST_PRECEDENCE)
@RestControllerAdvice(assignableTypes = WorkbenchCliAuthorizationController.class)
public final class WorkbenchCliAuthorizationAdvice {
    private static final Logger log = LoggerFactory.getLogger(WorkbenchCliAuthorizationAdvice.class);
    @ExceptionHandler(WorkbenchCliAuthorizationException.class)
    public ResponseEntity<Failure> rejected(WorkbenchCliAuthorizationException error, HttpServletRequest request) {
        return failure(error.status(), error.getMessage(), request);
    }

    @ExceptionHandler(WorkbenchMembershipException.class)
    public ResponseEntity<Failure> membership(WorkbenchMembershipException error, HttpServletRequest request) {
        return failure(error.reason() == WorkbenchMembershipException.Reason.LOGIN_EXPIRED ? 401 : 403,
                "当前账号无法确认工作台准入", request);
    }

    @ExceptionHandler({ServletRequestBindingException.class, HttpMessageNotReadableException.class})
    public ResponseEntity<Failure> malformed(Exception error, HttpServletRequest request) {
        return failure(400, "授权请求格式无效", request);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Failure> unavailable(Exception error, HttpServletRequest request) {
        log.warn("浏览器授权暂不可用 requestId={} exceptionType={}",
                request.getAttribute("workbench.cli.request_id"), error.getClass().getName());
        return failure(503, "授权服务暂时不可用", request);
    }

    private ResponseEntity<Failure> failure(int status, String message, HttpServletRequest request) {
        Object requestId = request.getAttribute("workbench.cli.request_id");
        int code = switch (status) {
            case 401 -> 4801;
            case 403 -> 4802;
            case 410 -> 4803;
            case 409 -> 4804;
            case 429 -> 4805;
            case 503 -> 4806;
            default -> 4800;
        };
        var response = ResponseEntity.status(status);
        if (status == 429) response.header("Retry-After", "60");
        return response.body(new Failure(code, message, null, requestId instanceof String id ? id : ""));
    }

    public record Failure(int code, String message, Object data, String requestId) {}
}
