package club.boyuan.official.web.authorization;

import java.security.Principal;
import java.sql.Connection;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2DeviceCode;
import org.springframework.security.oauth2.core.OAuth2UserCode;
import org.springframework.security.oauth2.server.authorization.JdbcOAuth2AuthorizationService;
import org.springframework.security.oauth2.server.authorization.OAuth2Authorization;
import org.springframework.security.oauth2.server.authorization.OAuth2TokenType;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2AccessTokenAuthenticationToken;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2ClientAuthenticationToken;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2DeviceCodeAuthenticationProvider;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2DeviceCodeAuthenticationToken;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2RefreshTokenAuthenticationProvider;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2RefreshTokenAuthenticationToken;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2TokenRevocationAuthenticationProvider;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2TokenRevocationAuthenticationToken;
import org.springframework.security.oauth2.server.authorization.client.InMemoryRegisteredClientRepository;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClient;
import org.springframework.security.oauth2.server.authorization.context.AuthorizationServerContext;
import org.springframework.security.oauth2.server.authorization.context.AuthorizationServerContextHolder;
import org.springframework.security.oauth2.server.authorization.settings.AuthorizationServerSettings;
import org.springframework.security.oauth2.server.authorization.settings.OAuth2TokenFormat;
import org.springframework.security.oauth2.server.authorization.settings.TokenSettings;
import org.springframework.security.oauth2.server.authorization.token.DelegatingOAuth2TokenGenerator;
import org.springframework.security.oauth2.server.authorization.token.OAuth2AccessTokenGenerator;
import org.springframework.security.oauth2.server.authorization.token.OAuth2RefreshTokenGenerator;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 验证框架 JDBC 默认 schema 与序列化；只允许连接独立的本机 MySQL 探针库，不代表进程重启或并发验收。 */
@EnabledIfEnvironmentVariable(named = "CLI_AUTH_PROBE_DB_URL", matches = ".+")
class AuthorizationPersistenceProbeTest {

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
            new OAuth2AccessTokenGenerator(), new OAuth2RefreshTokenGenerator());
    private final List<String> createdAuthorizationIds = new ArrayList<>();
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
        DriverManagerDataSource dataSource = new DriverManagerDataSource(url,
                requiredEnvironment("CLI_AUTH_PROBE_DB_USER"), requiredEnvironment("CLI_AUTH_PROBE_DB_PASSWORD"));
        try (Connection connection = dataSource.getConnection()) {
            assertEquals("MySQL", connection.getMetaData().getDatabaseProductName());
            assertEquals(8, connection.getMetaData().getDatabaseMajorVersion());
            assertEquals("cli_auth_probe", connection.getCatalog());
            try (var tables = connection.getMetaData().getTables("cli_auth_probe", null,
                    "oauth2_authorization", new String[]{"TABLE"})) {
                if (!tables.next()) {
                    // 不改写框架 DDL；MySQL 不兼容默认 schema 时应直接失败并保留证据。
                    new ResourceDatabasePopulator(new ClassPathResource(
                            "org/springframework/security/oauth2/server/authorization/oauth2-authorization-schema.sql"))
                            .execute(dataSource);
                }
            }
        }
        jdbc = new JdbcTemplate(dataSource);
        authorizations = newStore();
        AuthorizationServerContext context = mock(AuthorizationServerContext.class);
        when(context.getIssuer()).thenReturn("https://authorization.example.test");
        when(context.getAuthorizationServerSettings()).thenReturn(AuthorizationServerSettings.builder()
                .issuer("https://authorization.example.test").build());
        AuthorizationServerContextHolder.setContext(context);
    }

    @AfterEach
    void removeOnlyProbeAuthorizations() {
        AuthorizationServerContextHolder.resetContext();
        if (jdbc != null) {
            createdAuthorizationIds.forEach(id -> jdbc.update("DELETE FROM oauth2_authorization WHERE id = ?", id));
        }
    }

    @Test
    void newlyConstructedStoreReadsIssuedTokensAndPrincipalUsingDefaultSerialization() {
        OAuth2AccessTokenAuthenticationToken issued = issueDeviceGrant();

        JdbcOAuth2AuthorizationService freshStore = newStore();
        OAuth2Authorization restored = freshStore.findByToken(
                issued.getAccessToken().getTokenValue(), OAuth2TokenType.ACCESS_TOKEN);

        assertNotNull(restored);
        assertTrue(restored.getAccessToken().isActive());
        assertTrue(restored.getRefreshToken().isActive());
        assertEquals(Set.of("workbench"), restored.getAuthorizedScopes());
        Principal principal = restored.getAttribute(Principal.class.getName());
        assertInstanceOf(UsernamePasswordAuthenticationToken.class, principal);
        assertEquals("member@example.test", principal.getName());
        assertEquals(restored.getId(), freshStore.findByToken(
                issued.getRefreshToken().getTokenValue(), OAuth2TokenType.REFRESH_TOKEN).getId());
    }

    @Test
    void rotatedRefreshSurvivesNewStoreWhileOldRefreshCannotBeReplayed() {
        OAuth2AccessTokenAuthenticationToken issued = issueDeviceGrant();
        OAuth2RefreshTokenAuthenticationToken request = refreshRequest(issued);

        OAuth2AccessTokenAuthenticationToken rotated = (OAuth2AccessTokenAuthenticationToken)
                new OAuth2RefreshTokenAuthenticationProvider(newStore(), tokens).authenticate(request);
        OAuth2AuthenticationException replay = assertThrows(OAuth2AuthenticationException.class,
                () -> new OAuth2RefreshTokenAuthenticationProvider(newStore(), tokens).authenticate(request));

        assertNotNull(rotated.getRefreshToken());
        assertFalse(issued.getRefreshToken().getTokenValue().equals(rotated.getRefreshToken().getTokenValue()),
                "Rotation must produce a different refresh token");
        assertNull(newStore().findByToken(issued.getRefreshToken().getTokenValue(), OAuth2TokenType.REFRESH_TOKEN));
        assertEquals("invalid_grant", replay.getError().getErrorCode());
        OAuth2Authorization restored = newStore().findByToken(
                rotated.getRefreshToken().getTokenValue(), OAuth2TokenType.REFRESH_TOKEN);
        assertNotNull(restored);
        assertTrue(restored.getRefreshToken().isActive());
        assertTrue(rotated.getAccessToken().getTokenValue().equals(restored.getAccessToken().getToken().getTokenValue()),
                "Stored access token must match the rotated authorization");
    }

    @Test
    void refreshRevocationPersistsWithoutInvalidatingIndependentAuthorization() {
        OAuth2AccessTokenAuthenticationToken revoked = issueDeviceGrant();
        OAuth2AccessTokenAuthenticationToken independent = issueDeviceGrant();

        new OAuth2TokenRevocationAuthenticationProvider(newStore()).authenticate(
                new OAuth2TokenRevocationAuthenticationToken(revoked.getRefreshToken().getTokenValue(),
                        authenticatedClient, "refresh_token"));

        OAuth2Authorization restored = newStore().findByToken(
                revoked.getRefreshToken().getTokenValue(), OAuth2TokenType.REFRESH_TOKEN);
        assertNotNull(restored);
        assertTrue(restored.getRefreshToken().isInvalidated());
        assertTrue(restored.getAccessToken().isInvalidated());
        OAuth2AuthenticationException rejected = assertThrows(OAuth2AuthenticationException.class,
                () -> new OAuth2RefreshTokenAuthenticationProvider(newStore(), tokens)
                        .authenticate(refreshRequest(revoked)));
        assertEquals("invalid_grant", rejected.getError().getErrorCode());
        OAuth2Authorization unaffected = newStore().findByToken(
                independent.getRefreshToken().getTokenValue(), OAuth2TokenType.REFRESH_TOKEN);
        assertNotNull(unaffected);
        assertTrue(unaffected.getRefreshToken().isActive());
        assertTrue(unaffected.getAccessToken().isActive());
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
                .principalName("member@example.test")
                .authorizationGrantType(AuthorizationGrantType.DEVICE_CODE)
                .authorizedScopes(Set.of("workbench"))
                .attribute(Principal.class.getName(), UsernamePasswordAuthenticationToken.authenticated(
                        "member@example.test", null, Set.of()))
                .token(deviceCode).token(userCode).invalidate(userCode).build();
        createdAuthorizationIds.add(approved.getId());
        authorizations.save(approved);
        return (OAuth2AccessTokenAuthenticationToken)
                new OAuth2DeviceCodeAuthenticationProvider(authorizations, tokens).authenticate(
                        new OAuth2DeviceCodeAuthenticationToken(deviceCode.getTokenValue(), authenticatedClient, Map.of()));
    }

    private OAuth2RefreshTokenAuthenticationToken refreshRequest(OAuth2AccessTokenAuthenticationToken issued) {
        assertNotNull(issued.getRefreshToken());
        return new OAuth2RefreshTokenAuthenticationToken(issued.getRefreshToken().getTokenValue(),
                authenticatedClient, Set.of(), Map.of());
    }

    private static String requiredEnvironment(String name) {
        String value = System.getenv(name);
        assertNotNull(value, "Configured probe requires " + name);
        assertFalse(value.isBlank(), "Configured probe requires nonblank " + name);
        return value;
    }
}
