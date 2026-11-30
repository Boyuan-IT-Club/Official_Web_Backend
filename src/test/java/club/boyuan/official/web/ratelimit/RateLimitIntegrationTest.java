package club.boyuan.official.web.ratelimit;

import static org.junit.jupiter.api.Assertions.*;

import club.boyuan.official.common.exception.RateLimitExceededException;
import club.boyuan.official.integration.ratelimit.RateLimitCounter;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

@SpringBootTest
class RateLimitIntegrationTest {
    @Autowired private RateLimitCounter counter;

    @Test
    void requestPathAndEmailRetainDistinctRedisBudgets() {
        String rule = "test-" + UUID.randomUUID();
        var path = new RateLimitRuleConfig();
        path.setName(rule);
        path.setPattern("/api/auth/register");
        path.setKeyType(RateLimitKeyType.REMOTE_ADDR);
        path.setLimit(1);
        path.setWindowSeconds(30);
        var email = new IdentityRateLimitRuleConfig();
        email.setLimit(1);
        email.setWindowSeconds(33);
        var config = new RateLimitProperties();
        config.setRules(List.of(path));
        config.setIdentityRules(Map.of(rule, email));
        var interceptor = new RateLimitInterceptor(config, counter);
        var identity = new IdentityRateLimiter(config, counter);
        var request = new MockHttpServletRequest("POST", "/api/auth/register");
        request.setRemoteAddr("192.0.2.10");
        var response = new MockHttpServletResponse();

        assertTrue(interceptor.preHandle(request, response, this));
        identity.acquireIdentityOrThrow(rule, "email:first@example.test");
        var byPath = assertThrows(RateLimitExceededException.class, () -> interceptor.preHandle(request, response, this));
        var byEmail = assertThrows(RateLimitExceededException.class, () -> identity.acquireIdentityOrThrow(rule, "email:first@example.test"));
        assertEquals(30, byPath.getRetryAfterSeconds());
        assertEquals(33, byEmail.getRetryAfterSeconds());
        request.setRemoteAddr("192.0.2.11");
        assertTrue(interceptor.preHandle(request, response, this));
        assertDoesNotThrow(() -> identity.acquireIdentityOrThrow(rule, "email:second@example.test"));
    }
}
