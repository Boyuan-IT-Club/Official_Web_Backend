package club.boyuan.official.web.security;

import club.boyuan.official.domain.organization.service.WorkbenchMembershipService;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import java.time.Instant;
import java.util.Date;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.autoconfigure.DispatcherServletPath;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.core.*;
import org.springframework.security.oauth2.server.authorization.*;
import org.springframework.security.oauth2.server.authorization.client.*;
import org.springframework.security.oauth2.server.authorization.settings.*;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.junit.jupiter.SpringExtension;
import org.springframework.test.context.web.WebAppConfiguration;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@ExtendWith(SpringExtension.class)
@WebAppConfiguration
@ActiveProfiles("workbench-cli-security-fixture")
@ContextConfiguration(classes = {SecurityConfig.class, WorkbenchCliSecurityConfiguration.class, WorkbenchCliSecurityTest.Fixture.class})
class WorkbenchCliSecurityTest {
    private static final String TOKEN = "wbcli_httpAccess";
    private static final String SECRET = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
    @Autowired WebApplicationContext context;
    @Autowired WorkbenchCliSecurityConfiguration properties;
    @Autowired JdbcOAuth2AuthorizationService authorizations;
    @Autowired RegisteredClientRepository clients;
    @Autowired WorkbenchMembershipService membership;
    @Autowired RedisTemplate<String, Object> redis;
    private MockMvc mvc;

    @BeforeEach void prepare() {
        reset(authorizations, clients, membership, redis);
        properties.setEnabled(true);
        ReflectionTestUtils.setField(context.getBean(JwtAuthenticationFilter.class), "secretKey", SECRET);
        var client = RegisteredClient.withId("registration-id").clientId("workbench-cli")
                .clientAuthenticationMethod(ClientAuthenticationMethod.NONE)
                .authorizationGrantType(AuthorizationGrantType.DEVICE_CODE).authorizationGrantType(AuthorizationGrantType.REFRESH_TOKEN)
                .scope("workbench").tokenSettings(TokenSettings.builder().accessTokenFormat(OAuth2TokenFormat.REFERENCE)
                        .reuseRefreshTokens(false).build()).build();
        when(clients.findById("registration-id")).thenReturn(client);
        when(authorizations.findByToken(TOKEN, OAuth2TokenType.ACCESS_TOKEN)).thenReturn(
                OAuth2Authorization.withRegisteredClient(client).id("http-grant").principalName("real-username")
                        .attribute(WorkbenchCliAuthentication.ACCOUNT_ID_ATTRIBUTE, "42")
                        .authorizationGrantType(AuthorizationGrantType.DEVICE_CODE).authorizedScopes(Set.of("workbench"))
                        .accessToken(new OAuth2AccessToken(OAuth2AccessToken.TokenType.BEARER, TOKEN,
                                Instant.now().minusSeconds(10), Instant.now().plusSeconds(600), Set.of("workbench"))).build());
        when(membership.accessContext()).thenReturn(
                new WorkbenchMembershipService.AccessContext("42", "展示姓名", true, true, false, "1", false));
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
    }

    @Test void cliIdentityTraversesRealChainWithoutJwtOrBlacklistParsing() throws Exception {
        mvc.perform(get("/api/workbench/access-context").servletPath("/api/workbench/access-context")
                        .header("Authorization", "Bearer " + TOKEN))
                .andExpect(status().isOk()).andExpect(content().string("real-username"));
        verifyNoInteractions(redis);
    }

    @Test void cliCannotUseAuthMeOrPublicLoginOrInternalServicePaths() throws Exception {
        mvc.perform(get("/api/auth/me").servletPath("/api/auth/me").header("Authorization", "Bearer " + TOKEN))
                .andExpect(status().isForbidden()).andExpect(content().contentTypeCompatibleWith("application/json"));
        mvc.perform(post("/api/auth/login").servletPath("/api/auth/login").header("Authorization", "Bearer " + TOKEN))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/internal/workbench/test").servletPath("/api/internal/workbench/test")
                        .header("Authorization", "Bearer " + TOKEN).header("X-Service-Token", "service-secret"))
                .andExpect(status().isUnauthorized());
        verifyNoInteractions(authorizations, redis);
    }

    @Test void disabledCliFailsWithJsonBeforeStorageLookup() throws Exception {
        properties.setEnabled(false);
        mvc.perform(get("/api/workbench/access-context").servletPath("/api/workbench/access-context")
                        .header("Authorization", "Bearer " + TOKEN))
                .andExpect(status().isUnauthorized()).andExpect(content().contentTypeCompatibleWith("application/json"))
                .andExpect(jsonPath("code").isNumber());
        verifyNoInteractions(authorizations, redis);
    }

    @Test void webJwtStillAuthenticatesAndPublicLoginStillIgnoresUnparseableJwt() throws Exception {
        String jwt = Jwts.builder().setSubject("web-username").setExpiration(Date.from(Instant.now().plusSeconds(300)))
                .signWith(Keys.hmacShaKeyFor(SECRET.getBytes(java.nio.charset.StandardCharsets.UTF_8))).compact();
        mvc.perform(get("/api/workbench/access-context").servletPath("/api/workbench/access-context")
                        .header("Authorization", "Bearer " + jwt))
                .andExpect(status().isOk()).andExpect(content().string("web-username"));
        mvc.perform(get("/api/auth/login").servletPath("/api/auth/login").header("Authorization", "Bearer malformed-jwt"))
                .andExpect(status().isOk());
        verifyNoInteractions(authorizations, membership);
    }

    @Configuration @EnableWebMvc
    @Profile("workbench-cli-security-fixture")
    static class Fixture {
        @Bean RedisTemplate<String, Object> redisTemplate() { return mock(RedisTemplate.class); }
        @Bean JwtAuthenticationFilter jwtAuthenticationFilter(RedisTemplate<String, Object> redis) { return new JwtAuthenticationFilter(redis); }
        @Bean ServiceTokenAuthenticationFilter serviceTokenAuthenticationFilter() { return new ServiceTokenAuthenticationFilter(); }
        @Bean JdbcOAuth2AuthorizationService authorizations() { return mock(JdbcOAuth2AuthorizationService.class); }
        @Bean RegisteredClientRepository clients() { return mock(RegisteredClientRepository.class); }
        @Bean WorkbenchMembershipService membership() { return mock(WorkbenchMembershipService.class); }
        @Bean DispatcherServletPath dispatcherServletPath() { return () -> ""; }
        @Bean ProbeController probeController() { return new ProbeController(); }
    }

    @RestController
    @Profile("workbench-cli-security-fixture")
    static class ProbeController {
        @GetMapping("/api/workbench/access-context") String identity(Authentication authentication) { return authentication.getName(); }
        @GetMapping("/api/auth/login") String publicLogin() { return "login"; }
    }
}
