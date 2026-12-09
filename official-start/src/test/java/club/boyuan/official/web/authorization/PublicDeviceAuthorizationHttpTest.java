package club.boyuan.official.web.authorization;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import java.security.Principal;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.AuthenticationProvider;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2ErrorCodes;
import org.springframework.security.oauth2.core.OAuth2UserCode;
import org.springframework.security.oauth2.server.authorization.InMemoryOAuth2AuthorizationService;
import org.springframework.security.oauth2.server.authorization.OAuth2Authorization;
import org.springframework.security.oauth2.server.authorization.OAuth2AuthorizationService;
import org.springframework.security.oauth2.server.authorization.OAuth2TokenType;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2ClientAuthenticationToken;
import org.springframework.security.oauth2.server.authorization.client.InMemoryRegisteredClientRepository;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClient;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClientRepository;
import org.springframework.security.oauth2.server.authorization.settings.AuthorizationServerSettings;
import org.springframework.security.oauth2.server.authorization.settings.OAuth2TokenFormat;
import org.springframework.security.oauth2.server.authorization.settings.TokenSettings;
import org.springframework.security.oauth2.server.authorization.token.DelegatingOAuth2TokenGenerator;
import org.springframework.security.oauth2.server.authorization.token.OAuth2AccessTokenGenerator;
import org.springframework.security.oauth2.server.authorization.token.OAuth2RefreshTokenGenerator;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.AuthenticationConverter;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.junit.jupiter.SpringExtension;
import org.springframework.test.context.web.WebAppConfiguration;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 仅验证框架协议端点和受限公开客户端扩展；内存批准 fixture 不代表真实浏览器批准或数据库事务。 */
@ExtendWith(SpringExtension.class)
@WebAppConfiguration
@ContextConfiguration(classes = PublicDeviceAuthorizationHttpTest.ProbeConfig.class)
class PublicDeviceAuthorizationHttpTest {
    private static final String CLIENT = "workbench-cli";
    private static final String SCOPE = "workbench";
    private static final String DEVICE_GRANT = AuthorizationGrantType.DEVICE_CODE.getValue();
    private static final String DEVICE_PATH = "/oauth2/device_authorization";
    private static final String TOKEN_PATH = "/oauth2/token";
    private static final String REVOKE_PATH = "/oauth2/revoke";
    private final ObjectMapper json = new ObjectMapper();

    @Autowired WebApplicationContext context;
    @Autowired OAuth2AuthorizationService authorizations;
    private MockMvc http;

    @BeforeEach
    void createHttpClient() {
        http = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
    }

    @Test
    void publicDeviceGrantSupportsPendingExchangeRotationAndRevocation() throws Exception {
        JsonNode device = response(form(DEVICE_PATH).param("scope", SCOPE));
        assertThat(device.path("user_code").asText()).isNotBlank();
        assertThat(device.path("verification_uri").asText()).isEqualTo("https://workbench.example.invalid/cli/authorize");
        assertThat(device.path("expires_in").asInt()).isPositive();
        // RFC 8628 §3.2：未返回 interval 时，客户端按 5 秒轮询。
        assertThat(device.path("interval").asInt(5)).isPositive();

        String code = device.path("device_code").asText();
        http.perform(deviceExchange(code)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("authorization_pending"));

        approveWithFixture(code);
        JsonNode tokens = response(deviceExchange(code));
        String firstRefresh = tokens.path("refresh_token").asText();
        assertThat(tokens.path("access_token").asText()).isNotBlank().doesNotContain(".");
        assertThat(firstRefresh).isNotBlank();
        assertThat(tokens.path("scope").asText()).isEqualTo(SCOPE);

        JsonNode rotated = response(refresh(firstRefresh));
        String currentRefresh = rotated.path("refresh_token").asText();
        assertThat(currentRefresh).isNotBlank().isNotEqualTo(firstRefresh);
        assertThat(rotated.path("access_token").asText()).isNotEqualTo(tokens.path("access_token").asText());
        http.perform(refresh(firstRefresh)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("invalid_grant"));

        response(form(REVOKE_PATH).param("token", currentRefresh).param("token_type_hint", "refresh_token"));
        OAuth2Authorization revoked = authorizations.findByToken(currentRefresh, OAuth2TokenType.REFRESH_TOKEN);
        assertThat(revoked).isNotNull();
        assertThat(revoked.getRefreshToken().isInvalidated()).isTrue();
        http.perform(refresh(currentRefresh)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("invalid_grant"));
    }

    @Test
    void rejectsUnknownAndRepeatedClientIdentifiers() throws Exception {
        http.perform(post(DEVICE_PATH).contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("client_id", "unknown-cli").param("scope", SCOPE))
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.error").value("invalid_client"));
        http.perform(form(DEVICE_PATH).param("client_id", CLIENT).param("scope", SCOPE))
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.error").value("invalid_client"));
        http.perform(post(TOKEN_PATH).contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("client_id", "unknown-cli").param("grant_type", "refresh_token")
                        .param("refresh_token", "not-issued"))
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.error").value("invalid_client"));
    }

    @Test
    void deviceAuthorizationRejectsScopesOutsideTheWorkbenchPurpose() throws Exception {
        http.perform(form(DEVICE_PATH).param("scope", SCOPE + " unrelated-admin"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error").value("invalid_scope"));
    }

    @Test
    void noneAuthenticationCannotOpenOtherPathsOrGrants() throws Exception {
        http.perform(form(TOKEN_PATH).param("grant_type", "client_credentials"))
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.error").value("invalid_client"));
        http.perform(form(TOKEN_PATH).param("grant_type", DEVICE_GRANT, "refresh_token"))
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.error").value("invalid_client"));
        http.perform(form("/oauth2/introspect").param("token", "not-issued"))
                .andExpect(status().is4xxClientError());
        http.perform(form("/api/internal/workbench/dev-members"))
                .andExpect(status().isForbidden());
    }

    @Test
    void pkceParametersCannotAuthenticateThePublicClientAtIntrospection() throws Exception {
        http.perform(form("/oauth2/introspect").param("token", "not-issued")
                        .param("grant_type", "authorization_code")
                        .param("code", "not-issued-code").param("code_verifier", "not-issued-verifier"))
                .andExpect(status().is4xxClientError());
    }

    @Test
    void pkceParametersCannotOpenAnUnsupportedTokenGrant() throws Exception {
        http.perform(form(TOKEN_PATH).param("grant_type", "authorization_code")
                        .param("code", "not-issued-code").param("code_verifier", "not-issued-verifier"))
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.error").value("invalid_client"));
    }

    private MockHttpServletRequestBuilder form(String path) {
        return post(path).contentType(MediaType.APPLICATION_FORM_URLENCODED).param("client_id", CLIENT);
    }

    private MockHttpServletRequestBuilder deviceExchange(String code) {
        return form(TOKEN_PATH).param("grant_type", DEVICE_GRANT).param("device_code", code);
    }

    private MockHttpServletRequestBuilder refresh(String token) {
        return form(TOKEN_PATH).param("grant_type", "refresh_token").param("refresh_token", token);
    }

    private JsonNode response(MockHttpServletRequestBuilder request) throws Exception {
        String body = http.perform(request).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        // RFC 7009 的成功撤销响应可以没有正文。
        return body.isBlank() ? json.createObjectNode() : json.readTree(body);
    }

    private void approveWithFixture(String deviceCode) {
        OAuth2Authorization pending = authorizations.findByToken(deviceCode, new OAuth2TokenType("device_code"));
        assertThat(pending).isNotNull();
        Authentication browser = UsernamePasswordAuthenticationToken.authenticated("fixture-user", null, List.of());
        // 只模拟框架批准后的存储状态，未验证本人 JWT、challenge、Origin 或研发组资格。
        authorizations.save(OAuth2Authorization.from(pending)
                .principalName(browser.getName())
                .attribute(Principal.class.getName(), browser)
                .authorizedScopes(Set.of(SCOPE))
                .invalidate(pending.getToken(OAuth2UserCode.class).getToken())
                .build());
    }

    @Configuration
    @EnableWebMvc
    @EnableWebSecurity
    static class ProbeConfig {
        @Bean
        RegisteredClientRepository clients() {
            RegisteredClient client = RegisteredClient.withId("public-device-probe")
                    .clientId(CLIENT).clientAuthenticationMethod(ClientAuthenticationMethod.NONE)
                    .authorizationGrantType(AuthorizationGrantType.DEVICE_CODE)
                    .authorizationGrantType(AuthorizationGrantType.REFRESH_TOKEN)
                    .scope(SCOPE)
                    .tokenSettings(TokenSettings.builder().accessTokenFormat(OAuth2TokenFormat.REFERENCE)
                            .reuseRefreshTokens(false).build())
                    .build();
            return new InMemoryRegisteredClientRepository(client);
        }

        @Bean
        OAuth2AuthorizationService authorizations() {
            return new InMemoryOAuth2AuthorizationService();
        }

        @Bean
        SecurityFilterChain protocol(HttpSecurity http, RegisteredClientRepository clients,
                                     OAuth2AuthorizationService authorizations) throws Exception {
            http.oauth2AuthorizationServer(server -> server
                    .registeredClientRepository(clients)
                    .authorizationService(authorizations)
                    .authorizationServerSettings(AuthorizationServerSettings.builder()
                            .issuer("https://issuer.example.invalid").build())
                    .tokenGenerator(new DelegatingOAuth2TokenGenerator(
                            new OAuth2AccessTokenGenerator(), new OAuth2RefreshTokenGenerator()))
                    .deviceAuthorizationEndpoint(endpoint -> endpoint
                            .verificationUri("https://workbench.example.invalid/cli/authorize"))
                    .clientAuthentication(authentication -> authentication
                            .authenticationConverter(new PublicDeviceNoneConverter())
                            .authenticationProvider(new PublicDeviceNoneProvider(clients))));
            http.csrf(csrf -> csrf.disable())
                    .authorizeHttpRequests(requests -> requests
                            .requestMatchers(DEVICE_PATH, TOKEN_PATH, REVOKE_PATH).authenticated()
                            .anyRequest().denyAll())
                    .exceptionHandling(errors -> errors.authenticationEntryPoint(new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED)));
            return http.build();
        }
    }

    /** NONE 只识别固定公开客户端的设备申请、设备兑换、刷新和撤销，不扩展其他端点。 */
    static final class PublicDeviceNoneConverter implements AuthenticationConverter {
        @Override
        public Authentication convert(HttpServletRequest request) {
            if (!"POST".equals(request.getMethod()) || !allowedPath(request)) return null;
            String[] ids = request.getParameterValues("client_id");
            if (ids == null || ids.length != 1 || !CLIENT.equals(ids[0])
                    || request.getHeader("Authorization") != null
                    || request.getParameter("client_secret") != null
                    || request.getParameter("client_assertion") != null) {
                throw new OAuth2AuthenticationException(OAuth2ErrorCodes.INVALID_CLIENT);
            }
            return new PublicDeviceClientAuthenticationToken();
        }

        private boolean allowedPath(HttpServletRequest request) {
            String path = request.getRequestURI();
            if (DEVICE_PATH.equals(path) || REVOKE_PATH.equals(path)) return true;
            if (!TOKEN_PATH.equals(path)) return false;
            String[] grants = request.getParameterValues("grant_type");
            if (grants == null || grants.length != 1
                    || !(DEVICE_GRANT.equals(grants[0]) || "refresh_token".equals(grants[0]))) {
                throw new OAuth2AuthenticationException(OAuth2ErrorCodes.INVALID_CLIENT);
            }
            return true;
        }
    }

    // 标记此 converter 的来源，不能让默认 PKCE converter 生成的认证请求获得本适配器的 NONE 放行。
    static final class PublicDeviceClientAuthenticationToken extends OAuth2ClientAuthenticationToken {
        PublicDeviceClientAuthenticationToken() {
            super(CLIENT, ClientAuthenticationMethod.NONE, null, Map.of());
        }
    }

    static final class PublicDeviceNoneProvider implements AuthenticationProvider {
        private final RegisteredClientRepository clients;

        PublicDeviceNoneProvider(RegisteredClientRepository clients) {
            this.clients = clients;
        }

        @Override
        public Authentication authenticate(Authentication authentication) {
            OAuth2ClientAuthenticationToken token = (OAuth2ClientAuthenticationToken) authentication;
            RegisteredClient client = clients.findByClientId(token.getName());
            if (!CLIENT.equals(token.getName()) || client == null
                    || !ClientAuthenticationMethod.NONE.equals(token.getClientAuthenticationMethod())
                    || !client.getClientAuthenticationMethods().contains(ClientAuthenticationMethod.NONE)) {
                throw new OAuth2AuthenticationException(OAuth2ErrorCodes.INVALID_CLIENT);
            }
            return new OAuth2ClientAuthenticationToken(client, ClientAuthenticationMethod.NONE, null);
        }

        @Override
        public boolean supports(Class<?> authentication) {
            return PublicDeviceClientAuthenticationToken.class.equals(authentication);
        }
    }
}
