package club.boyuan.official.web.account;

import club.boyuan.official.domain.account.dto.AuthLoginDTO;
import club.boyuan.official.domain.account.dto.RegisterDTO;
import club.boyuan.official.domain.account.dto.UserDTO;

import club.boyuan.official.common.dto.*;
import club.boyuan.official.persistence.entity.User;
import club.boyuan.official.domain.account.service.ILoginService;
import club.boyuan.official.domain.account.service.IUserService;
import club.boyuan.official.domain.account.service.impl.LoginServiceImpl.TokenVO;
import club.boyuan.official.common.utils.JwtTokenUtil;
import club.boyuan.official.messaging.EmailVerificationProducer;
import club.boyuan.official.common.utils.MessageUtils;
import club.boyuan.official.web.ratelimit.IdentityRateLimiter;
import club.boyuan.official.web.security.SsoSessionService;
import jakarta.servlet.http.HttpServletRequest;
import lombok.AllArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import jakarta.validation.Valid;
import club.boyuan.official.common.exception.BusinessException;
import club.boyuan.official.common.exception.BusinessExceptionEnum;
import club.boyuan.official.common.exception.RateLimitExceededException;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import club.boyuan.official.persistence.entity.Role;

/**
 * 认证控制器
 * 处理用户注册、登录、登出等认证相关操作
 */
@RestController
@RequestMapping("/api/auth")
@AllArgsConstructor
public class AuthController {

    private final ILoginService loginService;

    private final IUserService userService;

    private final JwtTokenUtil jwtTokenUtil;

    private final MessageUtils messageUtils;

    private final EmailVerificationProducer emailVerificationProducer;

    private final IdentityRateLimiter identityRateLimiter;

    private final SsoSessionService ssoSessionService;

    /**
     * 用户注册接口
     *
     * @param registerDTO 注册信息DTO。用户名不在其中——它由邮箱推导，见下方注释
     * @return 注册结果，包含用户ID和用户名
     */
    @PostMapping("/register")
    public ResponseEntity<ResponseMessage<?>> register(@Valid @RequestBody RegisterDTO registerDTO) {
        // 邮箱维度限流。刻意放在 try 之外：下面的 catch 会把 BusinessException 一律压成 400，
        // 限流必须以 429 + Retry-After 出去，前端才分得清「输错了」和「太频繁」。
        identityRateLimiter.acquireIdentityOrThrow("auth-register-email", "email:" + registerDTO.getEmail());
        try {
            // 验证密码和确认密码是否一致
            if (!registerDTO.getPassword().equals(registerDTO.getConfirmPassword())) {
                throw new BusinessException(BusinessExceptionEnum.PASSWORD_NOT_MATCH);
            }

            // 注册必须是「11 位学号 + @stu.ecnu.edu.cn」，用户名就是那 11 位学号，
            // 由后端在这里推导——不再接受客户端传值。
            //
            // 原先是前端 email.split('@')[0] 算好传过来，后端再对它独立做 4-20 的
            // 长度校验，同一个值两处各管一段。结果 cr@stu.ecnu.edu.cn 这种邮箱
            // 报出的是「用户名长度必须在4-20个字符之间」，指向一个注册表单里
            // 根本不存在的输入框。推导权收回来之后，这类错位没有发生的余地。
            //
            // 只卡注册：登录和找回密码不能用这条，库里有 admin、dinghuaye
            // 这类早期非学号账号，收紧会把他们锁在门外。
            String username = messageUtils.usernameFromStudentEmail(registerDTO.getEmail());
            messageUtils.validatePhone(registerDTO.getPhone());

            // 检查用户名是否已存在
            User existingUser = userService.getUserByUsername(username);
            if (existingUser != null) {
                throw new BusinessException(BusinessExceptionEnum.USERNAME_ALREADY_EXISTS);
            }

            // 检查邮箱是否已存在
            existingUser = userService.getUserByEmail(registerDTO.getEmail());
            if (existingUser != null) {
                throw new BusinessException(BusinessExceptionEnum.EMAIL_ALREADY_EXISTS);
            }

            // 检查手机号是否已存在
            existingUser = userService.getUserByPhone(registerDTO.getPhone());
            if (existingUser != null) {
                throw new BusinessException(BusinessExceptionEnum.PHONE_ALREADY_EXISTS);
            }
            
            // 验证邮箱验证码
            if (!loginService.verifyVerificationCode(registerDTO.getEmail(), registerDTO.getEmailCode())) {
                throw new BusinessException(BusinessExceptionEnum.INVALID_CAPTCHA);
            }

            // 转换RegisterDTO为UserDTO
            UserDTO userDTO = new UserDTO();
            userDTO.setUsername(username);
            userDTO.setPassword(registerDTO.getPassword());
            userDTO.setEmail(registerDTO.getEmail());
            userDTO.setPhone(registerDTO.getPhone());
            userDTO.setName(registerDTO.getName());
            // UserDTO已经没有role字段，移除setRole调用
            userDTO.setStatus(1); // 默认激活状态（Integer类型）

            // 注册用户
            User user = userService.register(userDTO);

            // 构建响应数据
            Map<String, Object> data = new HashMap<>();
            data.put("userId", user.getUserId());
            data.put("username", user.getUsername());

            return ResponseEntity.status(HttpStatus.CREATED)
                    .body(new ResponseMessage<>(201, "注册成功", data));
        } catch (BusinessException e) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(new ResponseMessage<>(e.getCode(), e.getMessage(), null));
        } catch (Exception e) {
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(new ResponseMessage<>(500, "服务器内部错误: " + e.getMessage(), null));
        }
    }

    /**
     * 发送邮箱验证码
     *
     * @param request 请求参数，包含email字段
     * @return 验证码发送结果
     */
    @PostMapping("/send-email-code")
    public ResponseEntity<ResponseMessage<?>> sendEmailCode(@RequestBody Map<String, String> request) {
        try {
            String email = request.get("email");
            if (email == null || email.isEmpty()) {
                return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                        .body(ResponseMessage.error(400, "邮箱不能为空"));
            }
            messageUtils.validateEmail(email);
            if (!email.endsWith("@stu.ecnu.edu.cn")) {
                throw new BusinessException(BusinessExceptionEnum.INVALID_EMAIL_FORMAT);
            }
            // 邮箱维度限流：校园 NAT 下一栋楼共用出口 IP，IP 维度只能放宽，
            // 真正防「同一个人狂点发送」的是这一道。
            identityRateLimiter.acquireIdentityOrThrow("auth-send-email-address", "email:" + email);
            // 生成验证码并写入 Redis（校验仍以 Redis 为准）
            String code = loginService.generateVerificationCode("email");
            loginService.saveVerificationCode(email, code, 300);
            // 投递到 RabbitMQ，由消费者异步发信，避免 SMTP 阻塞 HTTP 请求
            emailVerificationProducer.publish(email, code);
            return ResponseEntity.ok(new ResponseMessage<>(200, "验证码已发送，请查收邮箱", null));
        } catch (RateLimitExceededException e) {
            // 必须排在 BusinessException 之前：它是子类，被下面那条接住就会变成 400，
            // 前端就分不清「频率超了」和「参数错了」，也拿不到 Retry-After。
            throw e;
        } catch (BusinessException e) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(ResponseMessage.error(e.getCode(), e.getMessage()));
        } catch (Exception e) {
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(ResponseMessage.error(500, "服务器内部错误: " + e.getMessage()));
        }
    }

    /**
     * 发送手机验证码
     *
     * @param request 请求参数，包含phone字段
     * @return 验证码发送结果
     */
    @PostMapping("/send-sms-code")
    public ResponseEntity<ResponseMessage<?>> sendSmsCode(@RequestBody Map<String, String> request) {
        try {
            String phone = request.get("phone");
            if (phone == null || phone.isEmpty()) {
                return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                        .body(ResponseMessage.error(400, "手机号不能为空"));
            }
            messageUtils.validatePhone(phone);
            String code = loginService.generateVerificationCode("sms");
            loginService.saveVerificationCode(phone, code, 300);
            messageUtils.sendSms(phone);
            return ResponseEntity.ok(ResponseMessage.success());
        } catch (BusinessException e) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(ResponseMessage.error(e.getCode(), e.getMessage()));
        } catch (Exception e) {
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(ResponseMessage.error(500, "服务器内部错误: " + e.getMessage()));
        }
    }

    /**
     * 用户登录接口，支持多种认证方式
     *
     * @param authLoginDTO 登录信息DTO，包含auth_type和对应认证信息
     *                     auth_type支持：email-password、email-code、phone-password、phone-code、username-password
     * @return 登录结果，包含用户ID、角色和JWT令牌
     */
    @PostMapping("/login")
    public ResponseEntity<ResponseMessage<?>> login(
            @Valid @RequestBody AuthLoginDTO authLoginDTO,
            HttpServletRequest request) {
        try {
            User user;
            ResponseMessage<?> response;

            switch (authLoginDTO.getAuth_type()) {
                case "email-password":
                    // 验证邮箱格式
                    messageUtils.validateEmail(authLoginDTO.getAuth_id());
                    if (!authLoginDTO.getAuth_id().endsWith("@stu.ecnu.edu.cn")) {
                        throw new BusinessException(BusinessExceptionEnum.INVALID_EMAIL_FORMAT);
                    }
                    user = userService.getUserByEmail(authLoginDTO.getAuth_id());
                    response = loginService.loginByEmailPassword(authLoginDTO.getAuth_id(), authLoginDTO.getVerify());
                    break;
                case "email-code":
                    // 验证邮箱格式
                    messageUtils.validateEmail(authLoginDTO.getAuth_id());
                    if (!authLoginDTO.getAuth_id().endsWith("@stu.ecnu.edu.cn")) {
                        throw new BusinessException(BusinessExceptionEnum.INVALID_EMAIL_FORMAT);
                    }
                    user = userService.getUserByEmail(authLoginDTO.getAuth_id());

                    // 直接调用登录服务进行验证，避免重复验证验证码
                    response = loginService.loginByEmailCode(authLoginDTO.getAuth_id(), authLoginDTO.getVerify());
                    break;
                case "phone-password":
                    // 验证手机号格式
                    messageUtils.validatePhone(authLoginDTO.getAuth_id());
                    user = userService.getUserByPhone(authLoginDTO.getAuth_id());
                    response = loginService.loginByPhonePassword(authLoginDTO.getAuth_id(), authLoginDTO.getVerify());
                    break;
                case "phone-code":
                    // 验证手机号格式
                    messageUtils.validatePhone(authLoginDTO.getAuth_id());
                    user = userService.getUserByPhone(authLoginDTO.getAuth_id());

                    // 直接调用登录服务进行验证，避免重复验证验证码
                    response = loginService.loginByPhoneCode(authLoginDTO.getAuth_id(), authLoginDTO.getVerify());
                    break;
                case "username-password":
                    user = userService.getUserByUsername(authLoginDTO.getAuth_id());
                    response = loginService.loginByUsernamePassword(authLoginDTO.getAuth_id(), authLoginDTO.getVerify());
                    break;
                default:
                    return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                            .body(ResponseMessage.error(400, "不支持的认证方式"));
            }

            if (user == null) {
                return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                        .body(ResponseMessage.error(401, "用户不存在"));
            }

            if (response == null || response.getCode() != 200) {
                return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                        .body(ResponseMessage.error(401, response != null ? response.getMessage() : "登录失败"));
            }

            // 若浏览器已携带旧 SSO 会话 Cookie（例如切换账号），先吊销旧会话再签发新会话
            ssoSessionService.extractSessionId(request).ifPresent(ssoSessionService::revokeSession);

            // 创建跨子域 SSO 会话并签发绑定 sid 的 JWT；保持响应体结构与旧客户端完全兼容
            String sid = ssoSessionService.createSession(user.getUserId());
            ResponseMessage<?> sessionResponse = loginService.issueSessionToken(user.getUserId(), sid);
            TokenVO tokenVO = (sessionResponse != null && sessionResponse.getCode() == 200
                    && sessionResponse.getData() instanceof TokenVO issued)
                    ? issued
                    : (TokenVO) response.getData();
            String token = tokenVO.getToken();

            // 构建返回数据
            Map<String, Object> data = new HashMap<>();
            data.put("user_id", user.getUserId());
            List<String> roleNames = jwtTokenUtil.extractRoleNames(token);
            List<String> permissionCodes = jwtTokenUtil.extractPermissionCodes(token);
            data.put("token", token);
            // 添加角色信息到返回数据
            data.put("roleNames", roleNames);
            // 添加权限码到返回数据(SEC-01 #89 A2:官网通道首次登录就要完整身份)
            data.put("permissionCodes", permissionCodes);

            ResponseCookie ssoCookie = ssoSessionService.buildSessionCookie(sid);
            return ResponseEntity.ok()
                    .header(HttpHeaders.SET_COOKIE, ssoCookie.toString())
                    .body(ResponseMessage.success(data));
        } catch (BusinessException e) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(ResponseMessage.error(e.getCode(), e.getMessage()));
        } catch (Exception e) {
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(ResponseMessage.error(500, "服务器内部错误: " + e.getMessage()));
        }
    }

    /**
     * 获取当前登录用户的最小身份(候选 Agent 专用)。
     *
     * 与 /api/user/me 职责区分(ADR-0006 / #88,#89):
     * - /api/user/me:返回 user 全量(含 PII),供「我的资料」页
     * - /api/auth/me:只返回 userId/roleNames/permissionCodes,供 Agent 解析身份,
     *   防止 Agent 数据面扩大(不暴露电话/邮箱等)
     * 身份直接从 JWT claims 解,不查数据库(与 CLI 解 token 行为一致)。
     * logout 有 Redis 吊销 revokeToken 担保有效性。
     */
    @GetMapping("/me")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<ResponseMessage<?>> getAuthMe(
            @RequestHeader(value = "Authorization", required = false) String authorization) {
        try {
            if (authorization == null || !authorization.startsWith("Bearer ")) {
                return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                        .body(ResponseMessage.error(401, "缺少 Bearer token"));
            }
            String token = authorization.substring(7);
            Map<String, Object> data = new HashMap<>();
            Integer userId = jwtTokenUtil.extractUserId(token);
            data.put("userId", userId);
            data.put("roleNames", jwtTokenUtil.extractRoleNames(token));
            data.put("permissionCodes", jwtTokenUtil.extractPermissionCodes(token));
            // 补身份档案字段(供客服 agent 识别「我是谁」):name 查库(JWT 里没有)。
            // 最小暴露:只取姓名,不返回 phone/email 等 PII(ADR-0006/A2)。
            if (userId != null) {
                club.boyuan.official.persistence.entity.User u = userService.getUserById(userId);
                data.put("name", u == null ? null : u.getName());
            } else {
                data.put("name", null);
            }
            return ResponseEntity.ok(ResponseMessage.success(data));
        } catch (Exception e) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(ResponseMessage.error(401, "token 无效: " + e.getMessage()));
        }
    }

    /**
     * 跨子域静默换票接口：基于 HttpOnly SSO Cookie（boyuan_sso_sid）签发最新角色/权限的短期 JWT。
     * 强制校验 Origin 属于受信任业务域名白名单，防跨站 CSRF 窃取令牌。
     */
    @PostMapping("/session/exchange")
    public ResponseEntity<ResponseMessage<?>> exchangeSession(
            @RequestHeader(value = "Origin", required = false) String origin,
            HttpServletRequest request) {
        if (!ssoSessionService.isTrustedOrigin(origin)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(ResponseMessage.error(403, "不允许的请求来源"));
        }
        String sid = ssoSessionService.extractSessionId(request).orElse(null);
        if (sid == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(ResponseMessage.error(401, "未登录或会话已失效"));
        }
        Integer userId = ssoSessionService.findUserId(sid).orElse(null);
        if (userId == null) {
            ResponseCookie clearCookie = ssoSessionService.buildClearCookie();
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .header(HttpHeaders.SET_COOKIE, clearCookie.toString())
                    .body(ResponseMessage.error(401, "会话已过期，请重新登录"));
        }

        ResponseMessage<?> issued = loginService.issueSessionToken(userId, sid);
        if (issued == null || issued.getCode() != 200 || !(issued.getData() instanceof TokenVO tokenVO)) {
            ssoSessionService.revokeSession(sid);
            ResponseCookie clearCookie = ssoSessionService.buildClearCookie();
            HttpStatus status = (issued != null && issued.getCode() == 403)
                    ? HttpStatus.FORBIDDEN : HttpStatus.UNAUTHORIZED;
            int code = issued != null ? issued.getCode() : 401;
            String msg = issued != null ? issued.getMessage() : "会话已失效";
            return ResponseEntity.status(status)
                    .header(HttpHeaders.SET_COOKIE, clearCookie.toString())
                    .body(ResponseMessage.error(code, msg));
        }

        String token = tokenVO.getToken();
        User user = userService.getUserById(userId);
        Map<String, Object> data = new HashMap<>();
        data.put("user_id", userId);
        data.put("userId", userId);
        data.put("token", token);
        data.put("roleNames", jwtTokenUtil.extractRoleNames(token));
        data.put("permissionCodes", jwtTokenUtil.extractPermissionCodes(token));
        data.put("name", user == null ? null : user.getName());
        return ResponseEntity.ok(ResponseMessage.success(data));
    }

    /**
     * 用户全局登出接口：同时吊销 Bearer JWT 与跨子域 SSO 会话并清除 Cookie。
     * 允许仅凭 Cookie 或已过期 Bearer 调用，保证退出动作始终可完成。
     */
    @PostMapping("/logout")
    public ResponseEntity<ResponseMessage<?>> logout(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestHeader(value = "Origin", required = false) String origin,
            HttpServletRequest request) {
        if (origin != null && !origin.isBlank() && !ssoSessionService.isTrustedOrigin(origin)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(ResponseMessage.error(403, "不允许的请求来源"));
        }
        try {
            if (authorization != null && !authorization.isBlank()) {
                String token = authorization.startsWith("Bearer ") ? authorization.substring(7) : authorization;
                if (!token.isBlank()) {
                    try {
                        String tokenSid = jwtTokenUtil.extractSessionId(token);
                        if (tokenSid != null && !tokenSid.isBlank()) {
                            ssoSessionService.revokeSession(tokenSid);
                        }
                        jwtTokenUtil.revokeToken(token);
                    } catch (Exception ignored) {
                        // 令牌已过期或格式异常时仍继续清理 SSO 会话和 Cookie
                    }
                }
            }
            ssoSessionService.extractSessionId(request).ifPresent(ssoSessionService::revokeSession);
            ResponseCookie clearCookie = ssoSessionService.buildClearCookie();
            return ResponseEntity.ok()
                    .header(HttpHeaders.SET_COOKIE, clearCookie.toString())
                    .body(ResponseMessage.success());
        } catch (Exception e) {
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(ResponseMessage.error(500, "登出失败: " + e.getMessage()));
        }
    }

    /**
     * 重置密码接口
     *
     * @param request 包含邮箱/手机号、验证码和新密码的请求体
     * @return 密码重置结果
     */
    @PostMapping("/reset-password")
    public ResponseEntity<ResponseMessage<?>> resetPassword(@Valid @RequestBody Map<String, String> request) {
        try {
            String identifier = request.get("identifier");
            String code = request.get("code");
            String newPassword = request.get("newPassword");

            if (identifier == null || code == null || newPassword == null) {
                throw new BusinessException(BusinessExceptionEnum.MISSING_REQUIRED_FIELD);
            }

            // 验证验证码
            boolean codeValid = loginService.verifyVerificationCode(identifier, code);
            if (!codeValid) {
                throw new BusinessException(BusinessExceptionEnum.INVALID_CAPTCHA);
            }

            // 根据标识符查找用户
            User user = identifier.contains("@") ? userService.getUserByEmail(identifier) : userService.getUserByPhone(identifier);
            if (user == null) {
                throw new BusinessException(BusinessExceptionEnum.USER_NOT_FOUND);
            }

            // 更新密码
            userService.updatePassword(user.getUserId(), newPassword);
            return ResponseEntity.ok(ResponseMessage.success());
        } catch (BusinessException e) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(ResponseMessage.error(e.getCode(), e.getMessage()));
        } catch (Exception e) {
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(ResponseMessage.error(500, "密码重置失败: " + e.getMessage()));
        }
    }
}