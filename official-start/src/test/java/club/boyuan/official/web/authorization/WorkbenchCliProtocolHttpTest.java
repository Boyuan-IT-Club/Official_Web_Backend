package club.boyuan.official.web.authorization;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import club.boyuan.official.domain.organization.service.WorkbenchMembershipService;
import club.boyuan.official.integration.ratelimit.RateLimitCounter;
import club.boyuan.official.web.organization.WorkbenchAccessController;
import club.boyuan.official.web.security.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import javax.sql.DataSource;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.context.annotation.*;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.oauth2.server.authorization.JdbcOAuth2AuthorizationService;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.test.context.support.TestPropertySourceUtils;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.mock.web.MockServletContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

/** 在隔离 MySQL 中用真实 JWT 和生产协议装配贯通浏览器批准；成员资格与 Redis 由可控边界替身提供。 */
@EnabledIfEnvironmentVariable(named = "CLI_AUTH_PROBE_DB_URL", matches = ".+")
class WorkbenchCliProtocolHttpTest {
    private static final String ORIGIN = "https://workbench.example.invalid";
    private static final String SECRET = "protocol-http-test-signing-key-at-least-32-bytes-long";
    private final ObjectMapper json = new ObjectMapper();
    private AnnotationConfigWebApplicationContext context;
    private JdbcTemplate jdbc;
    private MockMvc http;

    @BeforeEach
    void startIsolatedProtocolApplication() throws Exception {
        DataSource source = guardedDataSource();
        jdbc = new JdbcTemplate(source);
        int tables = jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='cli_auth_probe' AND table_name='oauth2_authorization'", Integer.class);
        int existingGrants = tables == 0 ? 0 : jdbc.queryForObject("SELECT COUNT(*) FROM oauth2_authorization", Integer.class);
        assertThat(existingGrants)
                .as("Only an empty dedicated probe store may be reset").isZero();
        jdbc.execute("DROP TABLE IF EXISTS workbench_refresh_history");
        jdbc.execute("DROP TABLE IF EXISTS oauth2_authorization");
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V81__workbench_cli_authorization.sql")).execute(source);
        context = new AnnotationConfigWebApplicationContext();
        context.getEnvironment().setActiveProfiles("workbench-cli-protocol-fixture");
        context.setServletContext(new MockServletContext());
        TestPropertySourceUtils.addInlinedPropertiesToEnvironment(context,
                "jwt.secret=" + SECRET, "workbench.cli-auth.enabled=true", "workbench.cli-auth.issuer=https://issuer.example.invalid",
                "workbench.cli-auth.verification-uri=" + ORIGIN + "/cli/authorize");
        context.register(ProtocolApplication.class);
        context.refresh();
        http = MockMvcBuilders.webAppContextSetup(context)
                .addFilter(new WorkbenchCliProtocolRequestFilter(context.getBean(RateLimitCounter.class)))
                .apply(springSecurity()).build();
    }

    @AfterEach
    void removeDedicatedAuthorizationFixtures() {
        if (context != null) context.close();
        if (jdbc != null) {
            jdbc.update("DELETE FROM workbench_refresh_history");
            jdbc.update("DELETE FROM oauth2_authorization");
        }
    }

    @Test
    void realJwtApprovesFrameworkDeviceThenAccessRefreshAndRevokeUseProductionProviders() throws Exception {
        JsonNode device = response(form("/oauth2/device_authorization").param("scope", "workbench"));
        assertThat(device.path("expires_in").asLong()).isEqualTo(900);
        anchorClockToDevice(device.path("device_code").asText());
        assertThat(device.path("verification_uri").asText()).isEqualTo(ORIGIN + "/cli/authorize");
        String userCode = device.path("user_code").asText();
        String browser = jwt();
        JsonNode approval = response(get("/api/cli/authorization/context").param("user_code", userCode)
                .header("Origin", ORIGIN).header("Authorization", "Bearer " + browser));
        assertThat(approval.path("data").path("expiresAt").isTextual()).isTrue();
        assertThat(Instant.parse(approval.path("data").path("expiresAt").asText())).isNotNull();
        assertThat(approval.path("data").path("clientName").asText()).isEqualTo("Workbench CLI");
        http.perform(post("/api/cli/authorization/decision").header("Origin", ORIGIN)
                        .header("Authorization", "Bearer " + browser).contentType("application/json")
                        .content(json.writeValueAsString(java.util.Map.of("userCode", userCode,
                                "challenge", approval.path("data").path("challenge").asText(), "decision", "approve"))))
                .andExpect(status().isOk());
        context.getBean(AdjustableClock.class).advanceSeconds(6);
        JsonNode issued = response(exchange(device.path("device_code").asText()));
        assertThat(issued.path("access_token").asText()).startsWith("wbcli_");
        http.perform(get("/api/workbench/access-context").servletPath("/api/workbench/access-context")
                        .header("Authorization", "Bearer " + issued.path("access_token").asText()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.userId").value("101"));
        JsonNode rotated = response(form("/oauth2/token").param("grant_type", "refresh_token")
                .param("refresh_token", issued.path("refresh_token").asText()));
        assertThat(rotated.path("refresh_token").asText()).isNotBlank().isNotEqualTo(issued.path("refresh_token").asText());
        http.perform(form("/oauth2/revoke").param("token", rotated.path("refresh_token").asText()))
                .andExpect(status().isOk());
        http.perform(form("/oauth2/token").param("grant_type", "refresh_token")
                        .param("refresh_token", rotated.path("refresh_token").asText()))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error").value("invalid_grant"));
    }

    @Test
    void browserRejectsWrongOriginAndCliBearerCannotApprove() throws Exception {
        http.perform(get("/api/cli/authorization/context").param("user_code", "unknown-code")
                        .header("Authorization", "Bearer " + jwt()).header("Origin", "https://attacker.example.invalid"))
                .andExpect(status().isForbidden()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.requestId").isNotEmpty());
        http.perform(get("/api/cli/authorization/context").param("user_code", "unknown-code")
                        .header("Authorization", "Bearer wbcli_unissued").header("Origin", ORIGIN))
                .andExpect(status().is4xxClientError()).andExpect(header().string("Cache-Control", "no-store"));
    }

    @Test
    void sameOriginBrowserGetWithoutOriginCanReadChallengeButDecisionStillRequiresOrigin() throws Exception {
        JsonNode device = response(form("/oauth2/device_authorization").param("scope", "workbench"));
        JsonNode firstApproval = response(get("/api/cli/authorization/context")
                .param("user_code", device.path("user_code").asText()).header("Sec-Fetch-Site", "same-origin")
                .header("Authorization", "Bearer " + jwt()));
        assertThat(firstApproval.path("data").path("challenge").asText()).isNotBlank();
        JsonNode approval = response(get("/api/cli/authorization/context")
                .param("user_code", device.path("user_code").asText()).header("Authorization", "Bearer " + jwt()));
        assertThat(approval.path("data").path("challenge").asText()).isNotBlank();
        http.perform(get("/api/cli/authorization/context").param("user_code", device.path("user_code").asText())
                        .header("Sec-Fetch-Site", "cross-site").header("Authorization", "Bearer " + jwt()))
                .andExpect(status().isForbidden());
        http.perform(get("/api/cli/authorization/context").param("user_code", device.path("user_code").asText())
                        .header("Sec-Fetch-Site", "same-site").header("Authorization", "Bearer " + jwt()))
                .andExpect(status().isForbidden());
        http.perform(post("/api/cli/authorization/decision").header("Authorization", "Bearer " + jwt())
                        .contentType("application/json").content(json.writeValueAsString(java.util.Map.of(
                                "userCode", device.path("user_code").asText(),
                                "challenge", approval.path("data").path("challenge").asText(), "decision", "approve"))))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value(4802));
    }

    @Test
    void parameterPollutionAndUnsupportedGrantsReturnStableOauthErrors() throws Exception {
        http.perform(form("/oauth2/device_authorization").param("client_id", "workbench-cli"))
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.error").value("invalid_client"))
                .andExpect(jsonPath("$.requestId").isNotEmpty());
        http.perform(form("/oauth2/token").param("grant_type", "authorization_code").param("code", "unissued"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error").value("unsupported_grant_type"));
    }

    @Test
    void pollingBackoffPersistsAndClockAdvancementAllowsTheNextPendingPoll() throws Exception {
        JsonNode device = response(form("/oauth2/device_authorization").param("scope", "workbench"));
        String code = device.path("device_code").asText();
        anchorClockToDevice(code);
        http.perform(exchange(code)).andExpect(status().isBadRequest()).andExpect(jsonPath("$.error").value("slow_down"));
        assertThat(storedPollInterval(code)).isEqualTo("10");
        context.getBean(AdjustableClock.class).advanceSeconds(11);
        http.perform(exchange(code)).andExpect(status().isBadRequest()).andExpect(jsonPath("$.error").value("authorization_pending"));
        assertThat(storedPollInterval(code)).isEqualTo("10");
        http.perform(exchange(code)).andExpect(status().isBadRequest()).andExpect(jsonPath("$.error").value("slow_down"));
        assertThat(storedPollInterval(code)).isEqualTo("15");
    }

    private JsonNode response(MockHttpServletRequestBuilder request) throws Exception {
        return json.readTree(http.perform(request).andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
    }

    private void anchorClockToDevice(String code) {
        var authorization = context.getBean(JdbcOAuth2AuthorizationService.class).findByToken(code,
                new org.springframework.security.oauth2.server.authorization.OAuth2TokenType("device_code"));
        context.getBean(AdjustableClock.class).current = authorization
                .getToken(org.springframework.security.oauth2.core.OAuth2DeviceCode.class).getToken().getIssuedAt();
    }

    private String storedPollInterval(String code) {
        var freshStore = new JdbcOAuth2AuthorizationService(new JdbcTemplate(context.getBean(DataSource.class)),
                context.getBean(org.springframework.security.oauth2.server.authorization.client.RegisteredClientRepository.class));
        return freshStore.findByToken(code,
                new org.springframework.security.oauth2.server.authorization.OAuth2TokenType("device_code"))
                .getAttribute("workbench.poll.interval");
    }

    private static MockHttpServletRequestBuilder form(String path) {
        return post(path).contentType("application/x-www-form-urlencoded").param("client_id", "workbench-cli");
    }

    private static MockHttpServletRequestBuilder exchange(String code) {
        return form("/oauth2/token").param("grant_type", "urn:ietf:params:oauth:grant-type:device_code").param("device_code", code);
    }

    private static String jwt() {
        return Jwts.builder().setSubject("protocol-member").claim("userId", 101)
                .setExpiration(Date.from(Instant.now().plusSeconds(300)))
                .signWith(Keys.hmacShaKeyFor(SECRET.getBytes(java.nio.charset.StandardCharsets.UTF_8))).compact();
    }

    private static DataSource guardedDataSource() throws Exception {
        String url = System.getenv("CLI_AUTH_PROBE_DB_URL");
        assertThat(url).matches("jdbc:mysql://(?:127\\.0\\.0\\.1|localhost|\\[::1\\]):[0-9]+/cli_auth_probe\\?(?:(?:useSSL|allowPublicKeyRetrieval|preserveInstants|forceConnectionTimeZoneToSession)=(?:true|false)|connectionTimeZone=UTC)(?:&(?:(?:useSSL|allowPublicKeyRetrieval|preserveInstants|forceConnectionTimeZoneToSession)=(?:true|false)|connectionTimeZone=UTC))*");
        assertThat(List.of(url.substring(url.indexOf('?') + 1).split("&"))).contains("preserveInstants=true", "connectionTimeZone=UTC", "forceConnectionTimeZoneToSession=true");
        var source = new DriverManagerDataSource(url, System.getenv("CLI_AUTH_PROBE_DB_USER"), System.getenv("CLI_AUTH_PROBE_DB_PASSWORD"));
        try (var connection = source.getConnection()) {
            assertThat(connection.getMetaData().getDatabaseProductName()).isEqualTo("MySQL");
            assertThat(connection.getMetaData().getDatabaseMajorVersion()).isEqualTo(8);
            assertThat(connection.getCatalog()).isEqualTo("cli_auth_probe");
        }
        return source;
    }

    @Configuration
    @Profile("workbench-cli-protocol-fixture")
    @EnableWebMvc
    @EnableWebSecurity
    @Import({WorkbenchCliProtocolConfiguration.class, WorkbenchCliSecurityConfiguration.class,
            WorkbenchCliAuthorizationController.class, WorkbenchCliAuthorizationAdvice.class, WorkbenchAccessController.class})
    static class ProtocolApplication {
        @Bean DataSource source() throws Exception { return guardedDataSource(); }
        @Bean @Primary AdjustableClock adjustableClock() { return new AdjustableClock(); }
        @Bean RateLimitCounter counter() {
            var counter = mock(RateLimitCounter.class);
            when(counter.tryAcquire(anyString(), anyString(), anyInt(), anyInt())).thenReturn(true);
            return counter;
        }
        @Bean WorkbenchMembershipService membership() {
            var membership = mock(WorkbenchMembershipService.class);
            when(membership.accessContext()).thenReturn(new WorkbenchMembershipService.AccessContext(
                    "101", "protocol-member", true, true, false, "1", false));
            return membership;
        }
        @Bean JwtAuthenticationFilter jwtFilter() {
            var filter = new JwtAuthenticationFilter(mock(RedisTemplate.class));
            ReflectionTestUtils.setField(filter, "secretKey", SECRET);
            return filter;
        }
        @Bean SecurityFilterChain applicationChain(HttpSecurity http, JwtAuthenticationFilter jwt,
                WorkbenchCliAuthenticationFilter cli) throws Exception {
            http.csrf(csrf -> csrf.disable()).authorizeHttpRequests(requests -> requests.anyRequest().authenticated())
                    .addFilterBefore(jwt, UsernamePasswordAuthenticationFilter.class)
                    .addFilterBefore(cli, JwtAuthenticationFilter.class);
            return http.build();
        }
    }

    private static final class AdjustableClock extends java.time.Clock {
        private Instant current = Instant.now();
        void advanceSeconds(long seconds) { current = current.plusSeconds(seconds); }
        @Override public java.time.ZoneId getZone() { return java.time.ZoneOffset.UTC; }
        @Override public java.time.Clock withZone(java.time.ZoneId zone) { return this; }
        @Override public Instant instant() { return current; }
    }
}
