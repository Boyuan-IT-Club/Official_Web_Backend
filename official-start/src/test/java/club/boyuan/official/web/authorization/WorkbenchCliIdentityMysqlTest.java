package club.boyuan.official.web.authorization;

import club.boyuan.official.domain.organization.model.DevRole;
import club.boyuan.official.domain.organization.service.DevMembershipLedger;
import club.boyuan.official.domain.organization.service.UserRoleService;
import club.boyuan.official.domain.organization.service.WorkbenchMembershipService;
import club.boyuan.official.persistence.repository.WorkbenchMemberRepository;
import club.boyuan.official.web.security.WorkbenchCliAuthentication;
import club.boyuan.official.web.security.WorkbenchCliAuthenticationFilter;
import club.boyuan.official.web.security.WorkbenchCliSecurityConfiguration;
import java.security.Principal;
import java.sql.Connection;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;
import org.springframework.security.oauth2.core.OAuth2DeviceCode;
import org.springframework.security.oauth2.core.OAuth2UserCode;
import org.springframework.security.oauth2.server.authorization.JdbcOAuth2AuthorizationService;
import org.springframework.security.oauth2.server.authorization.OAuth2Authorization;
import org.springframework.security.oauth2.server.authorization.OAuth2TokenType;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2AccessTokenAuthenticationToken;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2ClientAuthenticationToken;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2DeviceCodeAuthenticationToken;
import org.springframework.security.oauth2.server.authorization.client.InMemoryRegisteredClientRepository;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClient;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClientRepository;
import org.springframework.security.oauth2.server.authorization.context.AuthorizationServerContext;
import org.springframework.security.oauth2.server.authorization.context.AuthorizationServerContextHolder;
import org.springframework.security.oauth2.server.authorization.settings.AuthorizationServerSettings;
import org.springframework.security.oauth2.server.authorization.settings.OAuth2TokenFormat;
import org.springframework.security.oauth2.server.authorization.settings.TokenSettings;
import org.springframework.security.oauth2.server.authorization.token.DelegatingOAuth2TokenGenerator;
import org.springframework.security.oauth2.server.authorization.token.OAuth2RefreshTokenGenerator;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 在独立本机 MySQL 探针库贯通框架令牌、CLI 身份和实时成员资格，不装配完整应用。 */
@EnabledIfEnvironmentVariable(named = "CLI_AUTH_PROBE_DB_URL", matches = ".+")
class WorkbenchCliIdentityMysqlTest {
    private final RegisteredClient client = RegisteredClient.withId("mysql-probe-client")
            .clientId("workbench-cli")
            .clientAuthenticationMethod(ClientAuthenticationMethod.NONE)
            .authorizationGrantType(AuthorizationGrantType.DEVICE_CODE)
            .authorizationGrantType(AuthorizationGrantType.REFRESH_TOKEN)
            .scope("workbench")
            .tokenSettings(TokenSettings.builder().accessTokenFormat(OAuth2TokenFormat.REFERENCE)
                    .reuseRefreshTokens(false).build())
            .build();
    private final InMemoryRegisteredClientRepository clients = new InMemoryRegisteredClientRepository(client);
    private final OAuth2ClientAuthenticationToken authenticatedClient =
            new OAuth2ClientAuthenticationToken(client, ClientAuthenticationMethod.NONE, null);
    private final DelegatingOAuth2TokenGenerator tokens = new DelegatingOAuth2TokenGenerator(
            new WorkbenchCliAccessTokenGenerator(), new OAuth2RefreshTokenGenerator());
    private final List<String> createdAuthorizationIds = new ArrayList<>();
    private DriverManagerDataSource dataSource;
    private WorkbenchAuthorizationLifecycle lifecycle;
    private JdbcTemplate jdbc;
    private JdbcOAuth2AuthorizationService authorizations;

    @BeforeEach
    void configureDedicatedMysqlStore() throws Exception {
        String url = System.getenv("CLI_AUTH_PROBE_DB_URL");
        // 拒绝多主机、数据库覆盖参数和任意远端地址，防止探针误写业务数据库。
        assertTrue(url.matches("jdbc:mysql://(?:127\\.0\\.0\\.1|localhost|\\[::1\\]):[0-9]+/cli_auth_probe"
                + "\\?(?:(?:useSSL|allowPublicKeyRetrieval|preserveInstants|forceConnectionTimeZoneToSession)=(?:true|false)"
                + "|connectionTimeZone=UTC)(?:&(?:(?:useSSL|allowPublicKeyRetrieval|preserveInstants|forceConnectionTimeZoneToSession)"
                + "=(?:true|false)|connectionTimeZone=UTC))*"),
                "Probe requires a loopback MySQL URL with explicit port and database cli_auth_probe");
        assertTrue(List.of(url.substring(url.indexOf('?') + 1).split("&"))
                        .containsAll(List.of("preserveInstants=true", "connectionTimeZone=UTC",
                                "forceConnectionTimeZoneToSession=true")),
                "Framework schema requires MySQL instant preservation and UTC session options");
        dataSource = new DriverManagerDataSource(url,
                requiredEnvironment("CLI_AUTH_PROBE_DB_USER"), requiredEnvironment("CLI_AUTH_PROBE_DB_PASSWORD"));
        try (Connection connection = dataSource.getConnection()) {
            assertEquals("MySQL", connection.getMetaData().getDatabaseProductName());
            assertEquals(8, connection.getMetaData().getDatabaseMajorVersion());
            assertEquals("cli_auth_probe", connection.getCatalog());
        }
        JdbcTemplate schema = new JdbcTemplate(dataSource);
        int existingTables = schema.queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = 'cli_auth_probe' AND table_name = 'oauth2_authorization'", Integer.class);
        int existingGrants = existingTables == 0 ? 0 : schema.queryForObject("SELECT COUNT(*) FROM oauth2_authorization", Integer.class);
        assertEquals(0, existingGrants, "Schema reset requires an empty dedicated probe store");
        schema.execute("DROP TABLE IF EXISTS workbench_refresh_history");
        schema.execute("DROP TABLE IF EXISTS oauth2_authorization");
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V81__workbench_cli_authorization.sql"))
                .execute(dataSource);
        jdbc = new JdbcTemplate(dataSource);
        authorizations = newStore();
        lifecycle = new WorkbenchAuthorizationLifecycle(dataSource, clients, tokens);
        prepareMemberSchema();
        membership = new WorkbenchMembershipService(new WorkbenchMemberRepository(jdbc),
                new DevMembershipLedger(jdbc), mock(UserRoleService.class));
        var beans = new DefaultListableBeanFactory();
        beans.registerSingleton("authorizations", newStore());
        beans.registerSingleton("clients", clients);
        var properties = new WorkbenchCliSecurityConfiguration();
        properties.setEnabled(true);
        filter = new WorkbenchCliAuthenticationFilter(properties,
                beans.getBeanProvider(JdbcOAuth2AuthorizationService.class),
                beans.getBeanProvider(RegisteredClientRepository.class), membership);
        SecurityContextHolder.clearContext();
        configureIssuer();
    }

    private void configureIssuer() {
        AuthorizationServerContext context = mock(AuthorizationServerContext.class);
        when(context.getIssuer()).thenReturn("https://authorization.example.test");
        when(context.getAuthorizationServerSettings()).thenReturn(AuthorizationServerSettings.builder()
                .issuer("https://authorization.example.test").build());
        AuthorizationServerContextHolder.setContext(context);
    }


    private WorkbenchMembershipService membership;
    private WorkbenchCliAuthenticationFilter filter;
    private boolean memberSchemaOwned;

    @AfterEach
    void removeOnlyOwnedFixtures() {
        SecurityContextHolder.clearContext();
        AuthorizationServerContextHolder.resetContext();
        if (jdbc != null) {
            createdAuthorizationIds.forEach(id -> jdbc.update("DELETE FROM oauth2_authorization WHERE id = ?", id));
            if (memberSchemaOwned) {
                jdbc.execute("DROP TABLE IF EXISTS role_permission");
                jdbc.execute("DROP TABLE IF EXISTS user_role");
                jdbc.execute("DROP TABLE IF EXISTS permission");
                jdbc.execute("DROP TABLE IF EXISTS role");
                jdbc.execute("DROP TABLE IF EXISTS `user`");
            }
        }
    }

    @Test
    void frameworkIssuedAccessResolvesUsernameAndDatabaseMemberAfterJdbcReload() throws Exception {
        var issued = issueDeviceGrant();
        var stored = newStore().findByToken(issued.getAccessToken().getTokenValue(), OAuth2TokenType.ACCESS_TOKEN);
        assertNotNull(stored);
        assertTrue(issued.getAccessToken().getTokenValue().startsWith(WorkbenchCliAccessTokenGenerator.PREFIX));

        var result = request(issued.getAccessToken().getTokenValue());

        var identity = assertInstanceOf(WorkbenchCliAuthentication.class, result.authentication());
        assertEquals("cli-login@example.test", identity.getName());
        assertNotEquals("Display Name Only", identity.getName());
        assertEquals(stored.getId(), identity.getGrantId());
        assertEquals(91001, identity.getDetails());
        assertEquals(Set.of("workbench:access"), identity.getAuthorities().stream()
                .map(org.springframework.security.core.GrantedAuthority::getAuthority).collect(java.util.stream.Collectors.toSet()));
        assertTrue(result.access().canAccess());
        assertFalse(result.access().canManageMembers());
    }

    @ParameterizedTest
    @ValueSource(strings = {"frozen", "deleted", "missing", "unbound", "role-disabled", "access-revoked"})
    void sameAccessIsRejectedImmediatelyAfterDatabaseEligibilityChanges(String change) throws Exception {
        var issued = issueDeviceGrant();
        assertNotNull(request(issued.getAccessToken().getTokenValue()).authentication());

        changeEligibility(change);

        var rejected = request(issued.getAccessToken().getTokenValue());
        assertEquals(401, rejected.status());
        assertNull(rejected.authentication());
    }

    @Test
    void managementPermissionIsRecomputedFromDatabaseForSameAccess() throws Exception {
        var issued = issueDeviceGrant();
        assertFalse(request(issued.getAccessToken().getTokenValue()).access().canManageMembers());

        jdbc.update("INSERT INTO role_permission VALUES (92001, 93002)");
        assertTrue(request(issued.getAccessToken().getTokenValue()).access().canManageMembers());

        jdbc.update("DELETE FROM role_permission WHERE permission_id = 93002");
        assertFalse(request(issued.getAccessToken().getTokenValue()).access().canManageMembers());
    }

    @Test
    void lifecycleRevocationRejectsSameAccessWhileIndependentGrantStillWorks() throws Exception {
        var issued = issueDeviceGrant();
        var independent = issueDeviceGrant();
        assertNotNull(request(issued.getAccessToken().getTokenValue()).authentication());

        lifecycle.revoke(issued.getAccessToken().getTokenValue(), authenticatedClient);

        assertEquals(401, request(issued.getAccessToken().getTokenValue()).status());
        assertNotNull(request(independent.getAccessToken().getTokenValue()).authentication());
    }

    @Test
    void refreshTokenCannotEstablishCliAccessIdentity() throws Exception {
        var issued = issueDeviceGrant();
        assertNull(newStore().findByToken(issued.getRefreshToken().getTokenValue(), OAuth2TokenType.ACCESS_TOKEN));

        var result = request(issued.getRefreshToken().getTokenValue());

        assertNull(result.authentication());
        assertNull(result.access());
    }

    @Test
    void jdbcRoundTripPreservesSubsecondAccessTimesAndImmediateUsability() throws Exception {
        var issued = issueDeviceGrant();
        var existing = newStore().findByToken(issued.getAccessToken().getTokenValue(), OAuth2TokenType.ACCESS_TOKEN);
        Instant issuedAt = Instant.now().minusSeconds(5).truncatedTo(java.time.temporal.ChronoUnit.SECONDS).plusMillis(800);
        Instant expiresAt = issuedAt.plusSeconds(300);
        var access = new org.springframework.security.oauth2.core.OAuth2AccessToken(
                org.springframework.security.oauth2.core.OAuth2AccessToken.TokenType.BEARER,
                "wbcli_precision_fixture", issuedAt, expiresAt, Set.of("workbench"));

        authorizations.save(OAuth2Authorization.from(existing).accessToken(access).build());

        var restored = newStore().findByToken(access.getTokenValue(), OAuth2TokenType.ACCESS_TOKEN);
        assertNotNull(restored);
        assertEquals(issuedAt, restored.getAccessToken().getToken().getIssuedAt());
        assertEquals(expiresAt, restored.getAccessToken().getToken().getExpiresAt());
        assertNotNull(request(access.getTokenValue()).authentication());
    }

    @Test
    void reassignedUsernameCannotTransferExistingGrantToAnotherAccount() throws Exception {
        var issued = issueDeviceGrant();
        assertNotNull(request(issued.getAccessToken().getTokenValue()).authentication());

        jdbc.update("UPDATE `user` SET username = 'renamed-member@example.test' WHERE user_id = 91001");
        jdbc.update("INSERT INTO `user` VALUES (91002, 'cli-login@example.test', 'Replacement Account', 1, 0, 1)");
        jdbc.update("INSERT INTO user_role VALUES (91002, 92001)");

        var rejected = request(issued.getAccessToken().getTokenValue());
        assertEquals(401, rejected.status());
        assertNull(rejected.authentication());
    }

    @Test
    void downstreamFailureStillClearsCliRequestIdentity() throws Exception {
        var issued = issueDeviceGrant();
        var request = new MockHttpServletRequest("GET", "/api/workbench/access-context");
        request.setServletPath("/api/workbench/access-context");
        request.addHeader("Authorization", "Bearer " + issued.getAccessToken().getTokenValue());
        var failure = new jakarta.servlet.ServletException("endpoint failed");

        var thrown = assertThrows(jakarta.servlet.ServletException.class,
                () -> filter.doFilter(request, new MockHttpServletResponse(), (incoming, outgoing) -> {
                    assertInstanceOf(WorkbenchCliAuthentication.class,
                            SecurityContextHolder.getContext().getAuthentication());
                    throw failure;
                }));

        assertSame(failure, thrown);
        assertNull(SecurityContextHolder.getContext().getAuthentication());
    }

    private record Result(int status, Authentication authentication, WorkbenchMembershipService.AccessContext access) {}

    private Result request(String token) throws Exception {
        assertNull(SecurityContextHolder.getContext().getAuthentication(), "Previous request leaked an identity");
        var request = new MockHttpServletRequest("GET", "/api/workbench/access-context");
        request.setServletPath("/api/workbench/access-context");
        request.addHeader("Authorization", "Bearer " + token);
        var response = new MockHttpServletResponse();
        var identity = new AtomicReference<Authentication>();
        var access = new AtomicReference<WorkbenchMembershipService.AccessContext>();
        try {
            filter.doFilter(request, response, (incoming, outgoing) -> {
                Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
                identity.set(authentication);
                if (authentication != null) access.set(membership.accessContext());
            });
            return new Result(response.getStatus(), identity.get(), access.get());
        } finally {
            assertNull(SecurityContextHolder.getContext().getAuthentication(), "CLI filter leaked its request identity");
            SecurityContextHolder.clearContext();
        }
    }

    private void changeEligibility(String change) {
        switch (change) {
            case "frozen" -> jdbc.update("UPDATE `user` SET status = 0 WHERE user_id = 91001");
            case "deleted" -> jdbc.update("UPDATE `user` SET is_deleted = 1 WHERE user_id = 91001");
            case "missing" -> jdbc.update("DELETE FROM `user` WHERE user_id = 91001");
            case "unbound" -> jdbc.update("DELETE FROM user_role WHERE user_id = 91001");
            case "role-disabled" -> jdbc.update("UPDATE role SET status = 0 WHERE role_id = 92001");
            case "access-revoked" -> jdbc.update("DELETE FROM role_permission WHERE permission_id = 93001");
            default -> throw new IllegalArgumentException(change);
        }
    }

    private void prepareMemberSchema() {
        // 仅验证真实 repository 准入 SQL；这五张最小表不代表完整 Flyway 迁移验证。
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = 'cli_auth_probe' AND table_name IN ('user','user_role','role','permission','role_permission')", Integer.class));
        memberSchemaOwned = true;
        jdbc.execute("CREATE TABLE `user` (user_id INT PRIMARY KEY, username VARCHAR(128) UNIQUE, name VARCHAR(128), status INT, is_deleted INT, workbench_membership_version BIGINT)");
        jdbc.execute("CREATE TABLE role (role_id INT PRIMARY KEY, role_code VARCHAR(128) UNIQUE, status INT)");
        jdbc.execute("CREATE TABLE permission (permission_id INT PRIMARY KEY, permission_code VARCHAR(128) UNIQUE)");
        jdbc.execute("CREATE TABLE user_role (user_id INT, role_id INT, PRIMARY KEY(user_id, role_id))");
        jdbc.execute("CREATE TABLE role_permission (role_id INT, permission_id INT, PRIMARY KEY(role_id, permission_id))");
        jdbc.update("INSERT INTO `user` VALUES (91001, 'cli-login@example.test', 'Display Name Only', 1, 0, 1)");
        jdbc.update("INSERT INTO role VALUES (92001, ?, 1)", DevRole.CODE);
        jdbc.update("INSERT INTO permission VALUES (93001, ?), (93002, ?)", DevRole.ACCESS, DevRole.MANAGE);
        jdbc.update("INSERT INTO user_role VALUES (91001, 92001)");
        jdbc.update("INSERT INTO role_permission VALUES (92001, 93001)");
    }
    private JdbcOAuth2AuthorizationService newStore() {
        // 保留框架默认 mapper，避免自定义 JSON 配置掩盖 Jackson 兼容问题。
        return new JdbcOAuth2AuthorizationService(jdbc, clients);
    }

    private OAuth2AccessTokenAuthenticationToken issueDeviceGrant() {
        Instant now = Instant.now();
        OAuth2DeviceCode deviceCode = new OAuth2DeviceCode(UUID.randomUUID().toString(), now, now.plusSeconds(300));
        OAuth2UserCode userCode = new OAuth2UserCode(UUID.randomUUID().toString(), now, now.plusSeconds(300));
        // 构造批准后的状态；真正的令牌由框架 provider 和 generator 签发。
        OAuth2Authorization approved = OAuth2Authorization.withRegisteredClient(client)
                .principalName("cli-login@example.test")
                .attribute(WorkbenchCliAuthentication.ACCOUNT_ID_ATTRIBUTE, "91001")
                .authorizationGrantType(AuthorizationGrantType.DEVICE_CODE)
                .authorizedScopes(Set.of("workbench"))
                .attribute(Principal.class.getName(), UsernamePasswordAuthenticationToken.authenticated(
                        "cli-login@example.test", null, Set.of()))
                .token(deviceCode).token(userCode).invalidate(userCode).build();
        createdAuthorizationIds.add(approved.getId());
        authorizations.save(approved);
        return (OAuth2AccessTokenAuthenticationToken)
                lifecycle.exchangeDeviceCode(
                        new OAuth2DeviceCodeAuthenticationToken(deviceCode.getTokenValue(), authenticatedClient, Map.of()));
    }

    private static String requiredEnvironment(String name) {
        String value = System.getenv(name);
        assertNotNull(value, "Configured probe requires " + name);
        assertFalse(value.isBlank(), "Configured probe requires nonblank " + name);
        return value;
    }
}
