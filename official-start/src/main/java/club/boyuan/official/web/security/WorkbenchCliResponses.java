package club.boyuan.official.web.security;

import club.boyuan.official.common.dto.ResponseMessage;
import club.boyuan.official.common.exception.BusinessExceptionEnum;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;

/** CLI 认证边界沿用官网的 JSON 错误契约，避免容器 HTML 错误页。 */
final class WorkbenchCliResponses {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private WorkbenchCliResponses() {}

    static void reject(HttpServletResponse response, int status) throws IOException {
        var error = status == HttpServletResponse.SC_FORBIDDEN
                ? BusinessExceptionEnum.PERMISSION_DENIED : BusinessExceptionEnum.USER_AUTHENTICATION_FAILED;
        response.setStatus(status);
        response.setContentType("application/json;charset=UTF-8");
        MAPPER.writeValue(response.getWriter(), new ResponseMessage<>(error.getCode(), error.getMessage(), null));
    }
}
