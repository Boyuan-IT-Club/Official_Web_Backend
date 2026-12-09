package club.boyuan.official.web.authorization;

import club.boyuan.official.integration.ratelimit.RateLimitCounter;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Map;
import javax.sql.DataSource;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.AuthenticationProvider;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;
import org.springframework.security.oauth2.core.OAuth2Token;
import org.springframework.security.oauth2.server.authorization.JdbcOAuth2AuthorizationService;
import org.springframework.security.oauth2.server.authorization.authentication.*;
import org.springframework.security.oauth2.server.authorization.client.*;
import org.springframework.security.oauth2.server.authorization.settings.*;
import org.springframework.security.oauth2.server.authorization.token.*;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.util.matcher.RequestMatcher;

/** 开关开启后只发布设备申请、兑换、刷新与撤销；其余授权服务器协议永不进入此链。 */
@Configuration
@ConditionalOnProperty(prefix = "workbench.cli-auth", name = "enabled", havingValue = "true")
@EnableConfigurationProperties(WorkbenchCliProtocolProperties.class)
public class WorkbenchCliProtocolConfiguration {
    @Bean
    RegisteredClientRepository workbenchCliRegisteredClients(WorkbenchCliProtocolProperties properties) {
        properties.validate();
        var settings = TokenSettings.builder().accessTokenFormat(OAuth2TokenFormat.REFERENCE).reuseRefreshTokens(false);
        if (properties.getAccessTokenTimeToLive() != null) settings.accessTokenTimeToLive(properties.getAccessTokenTimeToLive());
        if (properties.getRefreshTokenTimeToLive() != null) settings.refreshTokenTimeToLive(properties.getRefreshTokenTimeToLive());
        if (properties.getDeviceCodeTimeToLive() != null) settings.deviceCodeTimeToLive(properties.getDeviceCodeTimeToLive());
        return new InMemoryRegisteredClientRepository(RegisteredClient.withId("workbench-cli")
                .clientId("workbench-cli").clientName("Workbench CLI").clientAuthenticationMethod(ClientAuthenticationMethod.NONE)
                .authorizationGrantType(AuthorizationGrantType.DEVICE_CODE)
                .authorizationGrantType(AuthorizationGrantType.REFRESH_TOKEN).scope("workbench")
                .tokenSettings(settings.build()).build());
    }

    @Bean
    JdbcOAuth2AuthorizationService workbenchCliAuthorizations(DataSource source, RegisteredClientRepository clients) {
        return new JdbcOAuth2AuthorizationService(new JdbcTemplate(source), clients);
    }

    @Bean
    OAuth2TokenGenerator<? extends OAuth2Token> workbenchCliTokenGenerator() {
        return new DelegatingOAuth2TokenGenerator(new WorkbenchCliAccessTokenGenerator(), new OAuth2RefreshTokenGenerator());
    }

    @Bean
    @ConditionalOnMissingBean(java.time.Clock.class)
    java.time.Clock workbenchCliClock() { return java.time.Clock.systemUTC(); }

    @Bean
    WorkbenchAuthorizationLifecycle workbenchCliLifecycle(DataSource source, RegisteredClientRepository clients,
            OAuth2TokenGenerator<? extends OAuth2Token> tokens, java.time.Clock clock) {
        return new WorkbenchAuthorizationLifecycle(source, clients, tokens, clock);
    }

    @Bean
    FilterRegistrationBean<WorkbenchCliProtocolRequestFilter> workbenchCliProtocolMetadata(RateLimitCounter counter) {
        var registration = new FilterRegistrationBean<>(new WorkbenchCliProtocolRequestFilter(counter));
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 20);
        registration.addUrlPatterns("/oauth2/device_authorization", "/oauth2/token", "/oauth2/revoke",
                "/api/cli/authorization/context", "/api/cli/authorization/decision");
        return registration;
    }

    @Bean
    @Order(Ordered.HIGHEST_PRECEDENCE + 100)
    SecurityFilterChain workbenchCliProtocolChain(HttpSecurity http, RegisteredClientRepository clients,
            JdbcOAuth2AuthorizationService authorizations, OAuth2TokenGenerator<? extends OAuth2Token> tokens,
            WorkbenchAuthorizationLifecycle lifecycle, WorkbenchCliProtocolProperties properties) throws Exception {
        RequestMatcher endpoints = request -> "POST".equals(request.getMethod()) && java.util.Set.of(
                "/oauth2/device_authorization", "/oauth2/token", "/oauth2/revoke")
                .contains(request.getRequestURI().substring(request.getContextPath().length()));
        var publicClient = new WorkbenchCliPublicClientAuthentication(clients);
        var errors = (org.springframework.security.web.authentication.AuthenticationFailureHandler) (request, response, failure) -> {
            String error = failure instanceof org.springframework.security.oauth2.core.OAuth2AuthenticationException oauth
                    ? oauth.getError().getErrorCode() : "invalid_request";
            response.setStatus("invalid_client".equals(error) ? 401 : 400);
            response.setContentType("application/json;charset=UTF-8");
            Object id = request.getAttribute(WorkbenchCliProtocolRequestFilter.REQUEST_ID_ATTRIBUTE);
            new ObjectMapper().writeValue(response.getWriter(), Map.of("error", error,
                    "requestId", id == null ? java.util.UUID.randomUUID().toString() : id));
        };
        http.securityMatcher(endpoints).oauth2AuthorizationServer(server -> server
                .registeredClientRepository(clients).authorizationService(authorizations).tokenGenerator(tokens)
                .authorizationServerSettings(AuthorizationServerSettings.builder().issuer(properties.getIssuer()).build())
                .deviceAuthorizationEndpoint(endpoint -> endpoint.verificationUri(properties.getVerificationUri())
                        .errorResponseHandler(errors))
                .clientAuthentication(authentication -> authentication
                        .authenticationConverters(converters -> { converters.clear(); converters.add(publicClient); })
                        .authenticationProviders(providers -> { providers.clear(); providers.add(publicClient); })
                        .errorResponseHandler(errors))
                .tokenEndpoint(endpoint -> endpoint.authenticationProviders(providers -> {
                    providers.clear(); providers.add(new TokenProvider(lifecycle));
                }).errorResponseHandler(errors))
                .tokenRevocationEndpoint(endpoint -> endpoint.authenticationProviders(providers -> {
                    providers.clear(); providers.add(new RevocationProvider(lifecycle));
                }).errorResponseHandler(errors)));
        http.csrf(csrf -> csrf.disable()).sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(requests -> requests.anyRequest().authenticated());
        return http.build();
    }

    private record TokenProvider(WorkbenchAuthorizationLifecycle lifecycle) implements AuthenticationProvider {
        @Override
        public Authentication authenticate(Authentication authentication) {
            if (authentication instanceof OAuth2DeviceCodeAuthenticationToken device) return lifecycle.pollDeviceCode(device);
            return lifecycle.refresh((OAuth2RefreshTokenAuthenticationToken) authentication);
        }

        @Override
        public boolean supports(Class<?> type) {
            return OAuth2DeviceCodeAuthenticationToken.class.equals(type)
                    || OAuth2RefreshTokenAuthenticationToken.class.equals(type);
        }
    }

    private record RevocationProvider(WorkbenchAuthorizationLifecycle lifecycle) implements AuthenticationProvider {
        @Override
        public Authentication authenticate(Authentication authentication) {
            var revoke = (OAuth2TokenRevocationAuthenticationToken) authentication;
            lifecycle.revoke(revoke.getToken(), (OAuth2ClientAuthenticationToken) revoke.getPrincipal());
            return revoke;
        }

        @Override
        public boolean supports(Class<?> type) {
            return OAuth2TokenRevocationAuthenticationToken.class.equals(type);
        }
    }
}
