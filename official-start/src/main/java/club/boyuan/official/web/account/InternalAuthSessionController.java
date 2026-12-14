package club.boyuan.official.web.account;

import club.boyuan.official.common.dto.ResponseMessage;
import club.boyuan.official.common.utils.JwtTokenUtil;
import club.boyuan.official.domain.account.service.ILoginService;
import club.boyuan.official.domain.account.service.IUserService;
import club.boyuan.official.domain.account.service.impl.LoginServiceImpl.TokenVO;
import club.boyuan.official.persistence.entity.User;
import club.boyuan.official.web.security.SsoSessionService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.HashMap;
import java.util.Map;

/**
 * 供服务端渲染的内部业务（如运维台后端）按 SSO 会话 ID 查询当前身份与权限。
 * 仅允许持有 AUTH_SESSION_INTROSPECT 服务令牌的内部调用方访问。
 */
@RestController
@RequestMapping("/api/internal/auth/session")
public class InternalAuthSessionController {

    private final SsoSessionService ssoSessionService;
    private final ILoginService loginService;
    private final IUserService userService;
    private final JwtTokenUtil jwtTokenUtil;

    public InternalAuthSessionController(SsoSessionService ssoSessionService,
                                         ILoginService loginService,
                                         IUserService userService,
                                         JwtTokenUtil jwtTokenUtil) {
        this.ssoSessionService = ssoSessionService;
        this.loginService = loginService;
        this.userService = userService;
        this.jwtTokenUtil = jwtTokenUtil;
    }

    @PostMapping("/introspect")
    @PreAuthorize("hasAuthority('AUTH_SESSION_INTROSPECT')")
    public ResponseEntity<ResponseMessage<?>> introspect(@RequestBody Map<String, String> body) {
        String sid = body == null ? null : body.get("sid");
        Integer userId = ssoSessionService.findUserId(sid).orElse(null);
        if (userId == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(ResponseMessage.error(401, "会话不存在或已过期"));
        }
        ResponseMessage<?> issued = loginService.issueSessionToken(userId, sid);
        if (issued == null || issued.getCode() != 200 || !(issued.getData() instanceof TokenVO tokenVO)) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(ResponseMessage.error(401, issued != null ? issued.getMessage() : "账号不可用"));
        }
        String token = tokenVO.getToken();
        User user = userService.getUserById(userId);
        Map<String, Object> data = new HashMap<>();
        data.put("userId", userId);
        data.put("username", user == null ? null : user.getUsername());
        data.put("name", user == null ? null : user.getName());
        data.put("roleNames", jwtTokenUtil.extractRoleNames(token));
        data.put("permissionCodes", jwtTokenUtil.extractPermissionCodes(token));
        return ResponseEntity.ok(ResponseMessage.success(data));
    }
}
