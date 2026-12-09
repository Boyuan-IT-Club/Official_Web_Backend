package club.boyuan.official.web.authorization;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import club.boyuan.official.integration.ratelimit.RateLimitCounter;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClientRepository;

/** 验证默认关闭、配置边界和协议输入拒绝；数据库授权闭环由独立 HTTP 集成测试覆盖。 */
class WorkbenchCliProtocolTest {
    @Test
    void disabledConfigurationDoesNotRequireInfrastructureOrPublishProtocolBeans() {
        new ApplicationContextRunner().withUserConfiguration(WorkbenchCliProtocolConfiguration.class)
                .run(context -> assertThat(context).doesNotHaveBean(RegisteredClientRepository.class)
                        .doesNotHaveBean(WorkbenchAuthorizationLifecycle.class));
    }

    @Test
    void defaultClientDeviceGrantLastsFifteenMinutes() {
        var clients = new WorkbenchCliProtocolConfiguration().workbenchCliRegisteredClients(properties());

        assertThat(clients.findByClientId("workbench-cli").getTokenSettings().getDeviceCodeTimeToLive())
                .isEqualTo(Duration.ofMinutes(15));
    }

    @Test
    void explicitClientDeviceGrantLifetimeOverridesDefault() {
        var properties = properties();
        properties.setDeviceCodeTimeToLive(Duration.ofMinutes(2));

        var clients = new WorkbenchCliProtocolConfiguration().workbenchCliRegisteredClients(properties);

        assertThat(clients.findByClientId("workbench-cli").getTokenSettings().getDeviceCodeTimeToLive())
                .isEqualTo(Duration.ofMinutes(2));
    }

    @Test
    void rejectsUntrustedUrlsAndInvalidLifetimes() {
        var properties = properties();
        properties.setIssuer("http://issuer.example.invalid");
        assertThatThrownBy(properties::validate).isInstanceOf(IllegalArgumentException.class);
        properties.setIssuer("https://issuer.example.invalid");
        properties.setVerificationUri("https://workbench.example.invalid/other");
        assertThatThrownBy(properties::validate).isInstanceOf(IllegalArgumentException.class);
        properties.setVerificationUri("https://workbench.example.invalid/cli%2Fauthorize");
        assertThatThrownBy(properties::validate).isInstanceOf(IllegalArgumentException.class);
        properties.setVerificationUri("https://workbench.example.invalid:65536/cli/authorize");
        assertThatThrownBy(properties::validate).isInstanceOf(IllegalArgumentException.class);
        properties.setVerificationUri("http://127.0.0.1:3000/cli/authorize");
        properties.validate();
        assertThat(properties.getVerificationOrigin()).isEqualTo("http://127.0.0.1:3000");
    }

    @Test
    void rejectsDuplicateClientAndSecretPollution() {
        var converter = new WorkbenchCliPublicClientAuthentication(mock(RegisteredClientRepository.class));
        var request = deviceRequest();
        request.addParameter("client_id", "workbench-cli");
        assertThatThrownBy(() -> converter.convert(request)).isInstanceOf(OAuth2AuthenticationException.class);
        var polluted = deviceRequest();
        polluted.addParameter("client_assertion_type", "ignored-assertion");
        assertThatThrownBy(() -> converter.convert(polluted)).isInstanceOf(OAuth2AuthenticationException.class);
        var wrongMediaType = deviceRequest();
        wrongMediaType.setContentType("application/x-www-form-urlencoded-extra");
        assertThatThrownBy(() -> converter.convert(wrongMediaType)).isInstanceOf(OAuth2AuthenticationException.class);
    }

    @Test
    void rejectsQueryCredentialsAndUnsupportedGrant() {
        var converter = new WorkbenchCliPublicClientAuthentication(mock(RegisteredClientRepository.class));
        var query = deviceRequest();
        query.setQueryString("client_id=workbench-cli");
        assertThatThrownBy(() -> converter.convert(query)).isInstanceOf(OAuth2AuthenticationException.class);
        var token = deviceRequest();
        token.setRequestURI("/oauth2/token");
        token.addParameter("grant_type", "authorization_code");
        assertThatThrownBy(() -> converter.convert(token)).isInstanceOf(OAuth2AuthenticationException.class)
                .satisfies(error -> assertThat(((OAuth2AuthenticationException) error).getError().getErrorCode())
                        .isEqualTo("unsupported_grant_type"));
    }

    @Test
    void limitFailureKeepsRequestIdAndNoStoreWithoutExecutingEndpoint() throws Exception {
        RateLimitCounter counter = mock(RateLimitCounter.class);
        var filter = new WorkbenchCliProtocolRequestFilter(counter);
        var request = deviceRequest();
        request.setRemoteAddr("127.0.0.2");
        request.addHeader("X-Request-Id", "reviewable-request-id-1234567890123456");
        var response = new MockHttpServletResponse();
        filter.doFilter(request, response, new MockFilterChain());
        assertThat(response.getStatus()).isEqualTo(429);
        assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
        assertThat(response.getHeader("X-Request-Id")).isEqualTo("reviewable-request-id-1234567890123456");
        assertThat(response.getContentAsString()).contains("slow_down", "requestId");
    }

    @Test
    void counterOutageReturnsServiceUnavailable() throws Exception {
        RateLimitCounter counter = mock(RateLimitCounter.class);
        when(counter.tryAcquire("cli-auth-ip-/oauth2/device_authorization", "127.0.0.1", 10, 60))
                .thenThrow(new IllegalStateException("private infrastructure detail"));
        var response = new MockHttpServletResponse();
        new WorkbenchCliProtocolRequestFilter(counter).doFilter(deviceRequest(), response, new MockFilterChain());
        assertThat(response.getStatus()).isEqualTo(503);
        assertThat(response.getContentAsString()).contains("temporarily_unavailable").doesNotContain("private infrastructure");
    }

    private static MockHttpServletRequest deviceRequest() {
        var request = new MockHttpServletRequest("POST", "/oauth2/device_authorization");
        request.setContentType("application/x-www-form-urlencoded");
        request.addParameter("client_id", "workbench-cli");
        return request;
    }

    private static WorkbenchCliProtocolProperties properties() {
        var properties = new WorkbenchCliProtocolProperties();
        properties.setIssuer("https://issuer.example.invalid");
        properties.setVerificationUri("https://workbench.example.invalid/cli/authorize");
        return properties;
    }
}
