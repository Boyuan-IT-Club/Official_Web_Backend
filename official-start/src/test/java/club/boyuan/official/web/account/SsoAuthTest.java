package club.boyuan.official.web.account;

import club.boyuan.official.common.dto.ResponseMessage;
import club.boyuan.official.common.utils.JwtTokenUtil;
import club.boyuan.official.common.utils.MessageUtils;
import club.boyuan.official.domain.account.service.ILoginService;
import club.boyuan.official.domain.account.service.IUserService;
import club.boyuan.official.domain.account.service.impl.LoginServiceImpl.TokenVO;
import club.boyuan.official.messaging.EmailVerificationProducer;
import club.boyuan.official.persistence.entity.User;
import club.boyuan.official.web.ratelimit.IdentityRateLimiter;
import club.boyuan.official.web.security.SsoAuthProperties;
import club.boyuan.official.web.security.SsoSessionService;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * 统一登录 SSO 会话换票、全局退出与 Origin 白名单校验单测。
 */
class SsoAuthTest {

    private final ILoginService loginService = mock(ILoginService.class);
    private final IUserService userService = mock(IUserService.class);
    private final JwtTokenUtil jwtTokenUtil = mock(JwtTokenUtil.class);
    private final MessageUtils messageUtils = mock(MessageUtils.class);
    private final EmailVerificationProducer emailVerificationProducer = mock(EmailVerificationProducer.class);
    private final IdentityRateLimiter identityRateLimiter = mock(IdentityRateLimiter.class);
    private final StringRedisTemplate stringRedisTemplate = mock(StringRedisTemplate.class);
    @SuppressWarnings("unchecked")
    private final ValueOperations<String, String> valueOps = mock(ValueOperations.class);

    private SsoSessionService createSessionService() {
        when(stringRedisTemplate.opsForValue()).thenReturn(valueOps);
        SsoAuthProperties props = new SsoAuthProperties();
        props.setCookieName("boyuan_sso_sid");
        props.setCookieDomain("");
        props.setCookieSecure(false);
        return new SsoSessionService(props, stringRedisTemplate);
    }

    @Test
    void trustedOrigin_acceptsWhitelistAndLocalhost_rejectsOthers() {
        SsoSessionService sso = createSessionService();
        assertTrue(sso.isTrustedOrigin("https://official.boyuan.club"));
        assertTrue(sso.isTrustedOrigin("https://admin.boyuan.club"));
        assertTrue(sso.isTrustedOrigin("https://workbench.boyuan.club"));
        assertTrue(sso.isTrustedOrigin("http://localhost:3000"));
        assertTrue(sso.isTrustedOrigin("http://localhost:5173"));

        assertFalse(sso.isTrustedOrigin(null));
        assertFalse(sso.isTrustedOrigin(""));
        assertFalse(sso.isTrustedOrigin("https://evil.com"));
        assertFalse(sso.isTrustedOrigin("https://official.boyuan.club.evil.com"));
        assertFalse(sso.isTrustedOrigin("https://official.boyuan.club@evil.com"));
        assertFalse(sso.isTrustedOrigin("javascript:alert(1)"));
    }

    @Test
    void exchangeSession_untrustedOrigin_returns403() {
        SsoSessionService sso = createSessionService();
        AuthController controller = new AuthController(
                loginService, userService, jwtTokenUtil, messageUtils, emailVerificationProducer, identityRateLimiter, sso);

        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setCookies(new Cookie("boyuan_sso_sid", "sid-1"));
        ResponseEntity<ResponseMessage<?>> resp = controller.exchangeSession("https://evil.com", req);
        assertEquals(403, resp.getStatusCode().value());
    }

    @Test
    void exchangeSession_missingCookie_returns401() {
        SsoSessionService sso = createSessionService();
        AuthController controller = new AuthController(
                loginService, userService, jwtTokenUtil, messageUtils, emailVerificationProducer, identityRateLimiter, sso);

        ResponseEntity<ResponseMessage<?>> resp = controller.exchangeSession("http://localhost:5173", new MockHttpServletRequest());
        assertEquals(401, resp.getStatusCode().value());
    }

    @Test
    void exchangeSession_validCookie_issuesFreshTokenWithLatestRoles() {
        SsoSessionService sso = createSessionService();
        when(valueOps.get("sso:session:sid-ok")).thenReturn("42");

        User user = new User();
        user.setUserId(42);
        user.setName("开发组员");
        when(userService.getUserById(42)).thenReturn(user);

        ResponseMessage<Object> issued = new ResponseMessage<>(200, "ok", new TokenVO("fresh-jwt"));
        doAnswer(inv -> issued).when(loginService).issueSessionToken(42, "sid-ok");
        when(jwtTokenUtil.extractRoleNames("fresh-jwt")).thenReturn(List.of("官网开发组"));
        when(jwtTokenUtil.extractPermissionCodes("fresh-jwt")).thenReturn(List.of("workbench:access"));

        AuthController controller = new AuthController(
                loginService, userService, jwtTokenUtil, messageUtils, emailVerificationProducer, identityRateLimiter, sso);

        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setCookies(new Cookie("boyuan_sso_sid", "sid-ok"));

        ResponseEntity<ResponseMessage<?>> resp = controller.exchangeSession("https://workbench.boyuan.club", req);
        assertEquals(200, resp.getStatusCode().value());
        Map<?, ?> data = (Map<?, ?>) resp.getBody().getData();
        assertEquals("fresh-jwt", data.get("token"));
        assertEquals(42, data.get("user_id"));
        assertEquals("开发组员", data.get("name"));
        assertEquals(List.of("workbench:access"), data.get("permissionCodes"));
    }

    @Test
    void logout_revokesTokenAndSsoSessionAndClearsCookie() {
        SsoSessionService sso = createSessionService();
        when(jwtTokenUtil.extractSessionId("jwt-1")).thenReturn("sid-from-jwt");

        AuthController controller = new AuthController(
                loginService, userService, jwtTokenUtil, messageUtils, emailVerificationProducer, identityRateLimiter, sso);

        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setCookies(new Cookie("boyuan_sso_sid", "sid-from-cookie"));

        ResponseEntity<ResponseMessage<?>> resp = controller.logout("Bearer jwt-1", "http://localhost:3001", req);
        assertEquals(200, resp.getStatusCode().value());
        verify(jwtTokenUtil).revokeToken("jwt-1");
        verify(stringRedisTemplate).delete("sso:session:sid-from-jwt");
        verify(stringRedisTemplate).delete("sso:session:sid-from-cookie");
        String setCookie = resp.getHeaders().getFirst(HttpHeaders.SET_COOKIE);
        assertNotNull(setCookie);
        assertTrue(setCookie.contains("boyuan_sso_sid="));
        assertTrue(setCookie.contains("Max-Age=0"));
    }
}
