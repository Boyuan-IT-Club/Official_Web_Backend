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
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2DeviceCodeAuthenticationToken;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2RefreshTokenAuthenticationToken;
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

/** 在独立本机 MySQL 探针库验证授权生命周期；不装配 HTTP 端点。 */
@EnabledIfEnvironmentVariable(named = "CLI_AUTH_PROBE_DB_URL", matches = ".+")
class AuthorizationLifecycleMysqlTest {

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
        configureIssuer();
    }

    private void configureIssuer() {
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
    void replayCommitsInvalidationAndLeavesIndependentGrantActive() {
        var issued = issueDeviceGrant();
        var independent = issueDeviceGrant();
        var rotated = refresh(issued);
        assertThrows(OAuth2AuthenticationException.class, () -> refresh(issued));
        assertInactive(rotated);
        assertTrue(newStore().findByToken(independent.getRefreshToken().getTokenValue(),
                OAuth2TokenType.REFRESH_TOKEN).getRefreshToken().isActive());
    }

    @Test
    void logoutBeforeRefreshPreventsRevival() {
        var issued = issueDeviceGrant();
        lifecycle.revoke(issued.getAccessToken().getTokenValue(), authenticatedClient);
        assertThrows(OAuth2AuthenticationException.class, () -> refresh(issued));
        assertInactive(issued);
    }

    @Test
    void refreshBeforeLogoutRevokesRotatedCurrentGrantUsingHistory() {
        var issued = issueDeviceGrant();
        var rotated = refresh(issued);
        lifecycle.revoke(issued.getRefreshToken().getTokenValue(), authenticatedClient);
        assertInactive(rotated);
        assertThrows(OAuth2AuthenticationException.class, () -> refresh(rotated));
    }

    @Test
    void unknownAndWrongClientCannotRevokeGrant() {
        var issued = issueDeviceGrant();
        var other = RegisteredClient.from(client).id("unrelated").clientId("another-cli").build();
        var wrongClient = new OAuth2ClientAuthenticationToken(other, ClientAuthenticationMethod.NONE, null);
        lifecycle.revoke("unknown-refresh", authenticatedClient);
        assertThrows(OAuth2AuthenticationException.class, () -> lifecycle.revoke(
                issued.getRefreshToken().getTokenValue(), wrongClient));
        assertNotNull(refresh(issued).getRefreshToken());
    }

    @Test
    void otherRegistrationCannotUseHistoryToInvalidateCurrentGrant() {
        var issued = issueDeviceGrant();
        var rotated = refresh(issued);
        var other = RegisteredClient.from(client).id("other-registration").build();
        var wrongClient = new OAuth2ClientAuthenticationToken(other, ClientAuthenticationMethod.NONE, null);
        assertThrows(OAuth2AuthenticationException.class, () -> lifecycle.revoke(
                issued.getRefreshToken().getTokenValue(), wrongClient));
        assertTrue(newStore().findByToken(rotated.getRefreshToken().getTokenValue(),
                OAuth2TokenType.REFRESH_TOKEN).getRefreshToken().isActive());
    }

    @Test
    void concurrentSameRefreshInvalidatesWinnersTokensAfterLoserReturns() throws Exception {
        var issued = issueDeviceGrant();
        var start = new java.util.concurrent.CyclicBarrier(2);
        try (var executor = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> concurrentRefresh(issued, start));
            var second = executor.submit(() -> concurrentRefresh(issued, start));
            var results = java.util.Arrays.asList(first.get(15, java.util.concurrent.TimeUnit.SECONDS),
                    second.get(15, java.util.concurrent.TimeUnit.SECONDS));
            assertEquals(1, results.stream().filter(java.util.Objects::nonNull).count());
            assertInactive(results.stream().filter(java.util.Objects::nonNull).findFirst().orElseThrow());
        }
    }

    @Test
    void providerFailureRollsBackWithoutConsumingRefresh() {
        var issued = issueDeviceGrant();
        var grant = newStore().findByToken(issued.getRefreshToken().getTokenValue(), OAuth2TokenType.REFRESH_TOKEN);
        String sentinel = "0".repeat(64);
        var failing = new WorkbenchAuthorizationLifecycle(dataSource, clients, context -> {
            jdbc.update("INSERT INTO workbench_refresh_history (token_digest, authorization_id) VALUES (?, ?)", sentinel, grant.getId());
            throw new IllegalStateException("generator unavailable");
        });
        assertThrows(IllegalStateException.class, () -> failing.refresh(refreshRequest(issued)));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM workbench_refresh_history WHERE token_digest = ?", Integer.class, sentinel).intValue());
        assertNotNull(refresh(issued).getRefreshToken());
    }

    @Test
    void logoutWaitingForInFlightRefreshInvalidatesItsNewTokens() throws Exception {
        var issued = issueDeviceGrant();
        String authorizationId = newStore().findByToken(issued.getRefreshToken().getTokenValue(), OAuth2TokenType.REFRESH_TOKEN).getId();
        var generating = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var logoutStarted = new java.util.concurrent.CountDownLatch(1);
        var blocked = new WorkbenchAuthorizationLifecycle(dataSource, clients, context -> {
            generating.countDown();
            await(release);
            return tokens.generate(context);
        });
        try (var executor = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var refreshed = executor.submit(() -> {
                configureIssuer();
                try {
                    return (OAuth2AccessTokenAuthenticationToken) blocked.refresh(refreshRequest(issued));
                } finally {
                    AuthorizationServerContextHolder.resetContext();
                }
            });
            await(generating);
            var revoked = executor.submit(() -> {
                logoutStarted.countDown();
                lifecycle.revoke(issued.getRefreshToken().getTokenValue(), authenticatedClient);
            });
            await(logoutStarted);
            var blockingKeys = org.awaitility.Awaitility.await().pollInterval(java.time.Duration.ofMillis(20))
                    .atMost(java.time.Duration.ofSeconds(10)).until(() -> jdbc.queryForList(
                            "SELECT DISTINCT b.LOCK_DATA FROM performance_schema.data_lock_waits w JOIN performance_schema.data_locks b ON w.BLOCKING_ENGINE_LOCK_ID = b.ENGINE_LOCK_ID AND w.ENGINE = b.ENGINE WHERE b.OBJECT_SCHEMA = 'cli_auth_probe' AND b.OBJECT_NAME = 'oauth2_authorization' AND b.INDEX_NAME = 'PRIMARY'",
                            String.class), keys -> !keys.isEmpty());
            assertEquals(List.of("'" + authorizationId + "'"), blockingKeys,
                    "Blocking PRIMARY lock keys must identify the exact authorization row");
            release.countDown();
            var rotated = refreshed.get(15, java.util.concurrent.TimeUnit.SECONDS);
            revoked.get(15, java.util.concurrent.TimeUnit.SECONDS);
            assertInactive(rotated);
        } finally {
            release.countDown();
        }
    }

    @Test
    void refreshArrivingAfterConcurrentLogoutCommitCannotReviveGrant() throws Exception {
        var issued = issueDeviceGrant();
        var revoked = new java.util.concurrent.CountDownLatch(1);
        try (var executor = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var logout = executor.submit(() -> {
                lifecycle.revoke(issued.getRefreshToken().getTokenValue(), authenticatedClient);
                revoked.countDown();
            });
            var refresh = executor.submit(() -> {
                await(revoked);
                configureIssuer();
                try {
                    return assertThrows(OAuth2AuthenticationException.class, () -> refresh(issued));
                } finally {
                    AuthorizationServerContextHolder.resetContext();
                }
            });
            logout.get(15, java.util.concurrent.TimeUnit.SECONDS);
            assertEquals("invalid_grant", refresh.get(15, java.util.concurrent.TimeUnit.SECONDS).getError().getErrorCode());
            assertInactive(issued);
        }
    }

    private static void await(java.util.concurrent.CountDownLatch latch) {
        try {
            assertTrue(latch.await(10, java.util.concurrent.TimeUnit.SECONDS), "Concurrent operation did not reach expected boundary");
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new AssertionError(exception);
        }
    }

    @Test
    void pendingDevicePreservesFrameworkPendingError() {
        var grant = saveDeviceGrant("pending");
        var error = assertThrows(OAuth2AuthenticationException.class, () -> exchange(grant));
        assertEquals("authorization_pending", error.getError().getErrorCode());
        assertNull(newStore().findById(grant.getId()).getAccessToken());
    }

    @Test
    void deniedDevicePreservesFrameworkDeniedError() {
        var grant = saveDeviceGrant("denied");
        var error = assertThrows(OAuth2AuthenticationException.class, () -> exchange(grant));
        assertEquals("access_denied", error.getError().getErrorCode());
        assertNull(newStore().findById(grant.getId()).getAccessToken());
    }

    @Test
    void expiredDeviceCommitsFrameworkInvalidationBeforeReturningError() {
        var grant = saveDeviceGrant("expired");
        var error = assertThrows(OAuth2AuthenticationException.class, () -> exchange(grant));
        assertEquals("expired_token", error.getError().getErrorCode());
        assertTrue(newStore().findById(grant.getId()).getToken(OAuth2DeviceCode.class).isInvalidated());
    }

    @Test
    void emptyScopePseudoApprovalRollsBackFrameworkIssuedTokens() {
        var pending = saveDeviceGrant("pending");
        var pseudoApproved = OAuth2Authorization.from(pending)
                .invalidate(pending.getToken(OAuth2UserCode.class).getToken()).build();
        authorizations.save(pseudoApproved);

        var error = assertThrows(OAuth2AuthenticationException.class, () -> exchange(pseudoApproved));

        assertEquals("invalid_grant", error.getError().getErrorCode());
        var restored = newStore().findById(pseudoApproved.getId());
        assertNull(restored.getAccessToken());
        assertNull(restored.getRefreshToken());
        assertTrue(restored.getToken(OAuth2DeviceCode.class).isActive());
    }

    @Test
    void repeatedDeviceExchangeCannotReplaceIssuedTokens() {
        var grant = saveDeviceGrant("approved");
        var issued = exchange(grant);
        var error = assertThrows(OAuth2AuthenticationException.class, () -> exchange(grant));
        assertEquals("access_denied", error.getError().getErrorCode());
        assertTrue(newStore().findByToken(issued.getRefreshToken().getTokenValue(), OAuth2TokenType.REFRESH_TOKEN)
                .getRefreshToken().isActive());
    }

    @Test
    void concurrentDeviceExchangeIssuesOnlyOneTokenPair() throws Exception {
        var grant = saveDeviceGrant("approved");
        var start = new java.util.concurrent.CyclicBarrier(2);
        try (var executor = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> concurrentExchange(grant, start));
            var second = executor.submit(() -> concurrentExchange(grant, start));
            var results = java.util.Arrays.asList(first.get(15, java.util.concurrent.TimeUnit.SECONDS),
                    second.get(15, java.util.concurrent.TimeUnit.SECONDS));
            assertEquals(1, results.stream().filter(java.util.Objects::nonNull).count());
            var issued = results.stream().filter(java.util.Objects::nonNull).findFirst().orElseThrow();
            assertTrue(newStore().findByToken(issued.getRefreshToken().getTokenValue(), OAuth2TokenType.REFRESH_TOKEN)
                    .getRefreshToken().isActive());
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"auth", "grant", "scope", "format", "reuse"})
    void unsupportedClientSettingsCannotRevokeCurrentGrant(String setting) {
        var issued = issueDeviceGrant();
        var changed = unsupportedClient(setting);
        var authentication = new OAuth2ClientAuthenticationToken(changed, ClientAuthenticationMethod.NONE, null);
        var error = assertThrows(OAuth2AuthenticationException.class,
                () -> lifecycle.revoke(issued.getRefreshToken().getTokenValue(), authentication));
        assertEquals("invalid_client", error.getError().getErrorCode());
        assertTrue(newStore().findByToken(issued.getRefreshToken().getTokenValue(), OAuth2TokenType.REFRESH_TOKEN)
                .getRefreshToken().isActive());
    }

    @Test
    void expandedRefreshScopeCannotConsumeCurrentToken() {
        var issued = issueDeviceGrant();
        var request = new OAuth2RefreshTokenAuthenticationToken(issued.getRefreshToken().getTokenValue(),
                authenticatedClient, Set.of("workbench", "admin"), Map.of());
        var error = assertThrows(OAuth2AuthenticationException.class, () -> lifecycle.refresh(request));
        assertEquals("invalid_scope", error.getError().getErrorCode());
        assertNotNull(refresh(issued).getRefreshToken());
    }

    @Test
    void historyInsertFailureRollsBackFrameworkTokenRotation() {
        var issued = issueDeviceGrant();
        jdbc.execute("CREATE TRIGGER lifecycle_reject_history BEFORE INSERT ON workbench_refresh_history FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'history unavailable'");
        try {
            assertThrows(org.springframework.dao.DataAccessException.class, () -> refresh(issued));
            var current = newStore().findByToken(issued.getRefreshToken().getTokenValue(), OAuth2TokenType.REFRESH_TOKEN);
            assertNotNull(current);
            assertTrue(current.getRefreshToken().isActive());
            assertTrue(current.getAccessToken().isActive());
            assertEquals(issued.getAccessToken().getTokenValue(), current.getAccessToken().getToken().getTokenValue());
            assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM workbench_refresh_history", Integer.class).intValue());
        } finally {
            jdbc.execute("DROP TRIGGER IF EXISTS lifecycle_reject_history");
        }
        assertNotNull(refresh(issued).getRefreshToken());
    }

    private RegisteredClient unsupportedClient(String setting) {
        var builder = RegisteredClient.from(client);
        switch (setting) {
            case "auth" -> builder.clientAuthenticationMethod(ClientAuthenticationMethod.CLIENT_SECRET_BASIC);
            case "grant" -> builder.authorizationGrantType(AuthorizationGrantType.CLIENT_CREDENTIALS);
            case "scope" -> builder.scope("admin");
            case "format" -> builder.tokenSettings(TokenSettings.builder().accessTokenFormat(OAuth2TokenFormat.SELF_CONTAINED).reuseRefreshTokens(false).build());
            case "reuse" -> builder.tokenSettings(TokenSettings.builder().accessTokenFormat(OAuth2TokenFormat.REFERENCE).reuseRefreshTokens(true).build());
            default -> throw new IllegalArgumentException(setting);
        }
        return builder.build();
    }

    private OAuth2Authorization saveDeviceGrant(String state) {
        Instant now = Instant.now();
        Instant expiry = state.equals("expired") ? now.minusSeconds(60) : now.plusSeconds(300);
        var device = new OAuth2DeviceCode(UUID.randomUUID().toString(), now.minusSeconds(300), expiry);
        var user = new OAuth2UserCode(UUID.randomUUID().toString(), now.minusSeconds(300), expiry);
        var builder = OAuth2Authorization.withRegisteredClient(client).principalName("member@example.test")
                .authorizationGrantType(AuthorizationGrantType.DEVICE_CODE)
                .attribute(Principal.class.getName(), UsernamePasswordAuthenticationToken.authenticated(
                        "member@example.test", null, Set.of()))
                .token(device).token(user);
        switch (state) {
            case "approved" -> builder.authorizedScopes(Set.of("workbench")).invalidate(user);
            case "denied" -> builder.invalidate(user).invalidate(device);
            case "pending", "expired" -> { }
            default -> throw new IllegalArgumentException(state);
        }
        var grant = builder.build();
        createdAuthorizationIds.add(grant.getId());
        authorizations.save(grant);
        return grant;
    }

    private OAuth2AccessTokenAuthenticationToken exchange(OAuth2Authorization grant) {
        return (OAuth2AccessTokenAuthenticationToken) lifecycle.exchangeDeviceCode(
                new OAuth2DeviceCodeAuthenticationToken(grant.getToken(OAuth2DeviceCode.class).getToken().getTokenValue(),
                        authenticatedClient, Map.of()));
    }

    private OAuth2AccessTokenAuthenticationToken concurrentExchange(OAuth2Authorization grant,
            java.util.concurrent.CyclicBarrier start) throws Exception {
        configureIssuer();
        try {
            start.await(10, java.util.concurrent.TimeUnit.SECONDS);
            return exchange(grant);
        } catch (OAuth2AuthenticationException exception) {
            assertEquals("access_denied", exception.getError().getErrorCode());
            return null;
        } finally {
            AuthorizationServerContextHolder.resetContext();
        }
    }

    private OAuth2AccessTokenAuthenticationToken concurrentRefresh(OAuth2AccessTokenAuthenticationToken issued,
            java.util.concurrent.CyclicBarrier start) throws Exception {
        configureIssuer();
        try {
            start.await(10, java.util.concurrent.TimeUnit.SECONDS);
            return refresh(issued);
        } catch (OAuth2AuthenticationException exception) {
            assertEquals("invalid_grant", exception.getError().getErrorCode());
            return null;
        } finally {
            AuthorizationServerContextHolder.resetContext();
        }
    }

    private OAuth2AccessTokenAuthenticationToken refresh(OAuth2AccessTokenAuthenticationToken issued) {
        return (OAuth2AccessTokenAuthenticationToken) lifecycle.refresh(refreshRequest(issued));
    }

    private void assertInactive(OAuth2AccessTokenAuthenticationToken issued) {
        var current = newStore().findByToken(issued.getRefreshToken().getTokenValue(), OAuth2TokenType.REFRESH_TOKEN);
        assertNotNull(current);
        assertTrue(current.getRefreshToken().isInvalidated());
        assertTrue(current.getAccessToken().isInvalidated());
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
                lifecycle.exchangeDeviceCode(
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
