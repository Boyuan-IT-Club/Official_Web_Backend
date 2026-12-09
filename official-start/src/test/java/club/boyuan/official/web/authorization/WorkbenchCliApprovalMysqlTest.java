package club.boyuan.official.web.authorization;

import java.security.Principal;
import java.sql.Connection;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2DeviceCode;
import org.springframework.security.oauth2.core.OAuth2UserCode;
import org.springframework.security.oauth2.server.authorization.JdbcOAuth2AuthorizationService;
import org.springframework.security.oauth2.server.authorization.OAuth2Authorization;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2ClientAuthenticationToken;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2DeviceCodeAuthenticationToken;
import org.springframework.security.oauth2.server.authorization.client.InMemoryRegisteredClientRepository;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClient;
import org.springframework.security.oauth2.server.authorization.settings.OAuth2TokenFormat;
import org.springframework.security.oauth2.server.authorization.settings.TokenSettings;
import org.springframework.security.oauth2.server.authorization.token.DelegatingOAuth2TokenGenerator;
import org.springframework.security.oauth2.server.authorization.token.OAuth2AccessTokenGenerator;
import org.springframework.security.oauth2.server.authorization.token.OAuth2RefreshTokenGenerator;
import static org.junit.jupiter.api.Assertions.*;

/** 独立 MySQL 验证浏览器确认与轮询状态；时间由可推进时钟控制。 */
@EnabledIfEnvironmentVariable(named = "CLI_AUTH_PROBE_DB_URL", matches = ".+")
class WorkbenchCliApprovalMysqlTest {
    private final RegisteredClient client = RegisteredClient.withId("approval-probe-client")
            .clientId("workbench-cli").clientName("Workbench CLI")
            .clientAuthenticationMethod(ClientAuthenticationMethod.NONE)
            .authorizationGrantType(AuthorizationGrantType.DEVICE_CODE)
            .authorizationGrantType(AuthorizationGrantType.REFRESH_TOKEN).scope("workbench")
            .tokenSettings(TokenSettings.builder().accessTokenFormat(OAuth2TokenFormat.REFERENCE)
                    .reuseRefreshTokens(false).build()).build();
    private final InMemoryRegisteredClientRepository clients = new InMemoryRegisteredClientRepository(client);
    private final OAuth2ClientAuthenticationToken authenticatedClient =
            new OAuth2ClientAuthenticationToken(client, ClientAuthenticationMethod.NONE, null);
    private final DelegatingOAuth2TokenGenerator tokens = new DelegatingOAuth2TokenGenerator(
            new OAuth2AccessTokenGenerator(), new OAuth2RefreshTokenGenerator());
    private final List<String> createdAuthorizationIds = new ArrayList<>();
    private final MutableClock clock = new MutableClock();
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
        lifecycle = new WorkbenchAuthorizationLifecycle(dataSource, clients, tokens, clock);
        var settings = org.springframework.security.oauth2.server.authorization.settings.AuthorizationServerSettings
                .builder().issuer("https://approval.example.test").build();
        var context = org.mockito.Mockito.mock(
                org.springframework.security.oauth2.server.authorization.context.AuthorizationServerContext.class);
        org.mockito.Mockito.when(context.getIssuer()).thenReturn(settings.getIssuer());
        org.mockito.Mockito.when(context.getAuthorizationServerSettings()).thenReturn(settings);
        org.springframework.security.oauth2.server.authorization.context.AuthorizationServerContextHolder.setContext(context);

    }

    @AfterEach
    void removeOnlyCreatedAuthorizations() {
        org.springframework.security.oauth2.server.authorization.context.AuthorizationServerContextHolder.resetContext();
        if (jdbc != null) createdAuthorizationIds.forEach(id ->
                jdbc.update("DELETE FROM oauth2_authorization WHERE id = ?", id));
    }

    @Test
    void contextOnlyStoresDigestAndDoesNotApprove() {
        var grant = pending();
        var challenge = lifecycle.approvalContext(code(grant), "42");
        var stored = reload(grant);
        assertEquals("Workbench CLI", challenge.clientName());
        assertTrue(stored.getAuthorizedScopes().isEmpty());
        assertFalse(stored.getToken(OAuth2UserCode.class).isInvalidated());
        assertNotEquals(challenge.challenge(), stored.getAttribute("workbench.approval.digest"));
        assertEquals(64, ((String) stored.getAttribute("workbench.approval.digest")).length());
        assertEquals("42", stored.getAttribute("workbench.approval.account"));
    }

    @Test
    void approveBindsStableAccountAndDropsBrowserCredentialsAndAuthorities() {
        var grant = pending();
        var challenge = lifecycle.approvalContext(code(grant), "42");
        lifecycle.decide(code(grant), challenge.challenge(), "42", browser(), true);
        var stored = reload(grant);
        Authentication principal = stored.getAttribute(Principal.class.getName());
        assertEquals("real-member", stored.getPrincipalName());
        assertEquals("42", stored.getAttribute("workbench.account_id"));
        assertEquals(Set.of("workbench"), stored.getAuthorizedScopes());
        assertTrue(stored.getToken(OAuth2UserCode.class).isInvalidated());
        assertFalse(stored.getToken(OAuth2DeviceCode.class).isInvalidated());
        assertNull(principal.getCredentials());
        assertTrue(principal.getAuthorities().isEmpty());
        assertNull(stored.getAttribute("workbench.approval.digest"));
    }

    @Test
    void denyInvalidatesBothCodesAndCannotBeApprovedAgain() {
        var grant = pending();
        var challenge = lifecycle.approvalContext(code(grant), "42");
        lifecycle.decide(code(grant), challenge.challenge(), "42", browser(), false);
        assertTrue(reload(grant).getToken(OAuth2DeviceCode.class).isInvalidated());
        assertTrue(reload(grant).getToken(OAuth2UserCode.class).isInvalidated());
        assertThrows(WorkbenchCliAuthorizationException.class, () ->
                lifecycle.decide(code(grant), challenge.challenge(), "42", browser(), true));
    }

    @Test
    void challengeCannotCrossAccountsOrBeGuessed() {
        var grant = pending();
        var challenge = lifecycle.approvalContext(code(grant), "42");
        assertThrows(WorkbenchCliAuthorizationException.class, () ->
                lifecycle.decide(code(grant), challenge.challenge(), "43", browser(), true));
        assertThrows(WorkbenchCliAuthorizationException.class, () ->
                lifecycle.decide(code(grant), "wrong-challenge", "42", browser(), true));
        assertTrue(reload(grant).getAuthorizedScopes().isEmpty());
        lifecycle.decide(code(grant), challenge.challenge(), "42", browser(), true);
    }

    @Test
    void reloadReplacesChallengeWithoutApproving() {
        var grant = pending();
        var first = lifecycle.approvalContext(code(grant), "42");
        var second = lifecycle.approvalContext(code(grant), "42");
        assertNotEquals(first.challenge(), second.challenge());
        assertThrows(WorkbenchCliAuthorizationException.class, () ->
                lifecycle.decide(code(grant), first.challenge(), "42", browser(), true));
        assertTrue(reload(grant).getAuthorizedScopes().isEmpty());
        lifecycle.decide(code(grant), second.challenge(), "42", browser(), true);
    }

    @Test
    void challengeExpiresBeforeLongLivedDeviceGrant() {
        var grant = pending(1800);
        var challenge = lifecycle.approvalContext(code(grant), "42");
        clock.advance(900);
        assertThrows(WorkbenchCliAuthorizationException.class, () ->
                lifecycle.decide(code(grant), challenge.challenge(), "42", browser(), true));
        assertTrue(reload(grant).getAuthorizedScopes().isEmpty());
    }

    @Test
    void challengeAllowsApprovalAfterFiveMinutes() {
        var grant = pending(1800);
        var challenge = lifecycle.approvalContext(code(grant), "42");

        clock.advance(301);
        lifecycle.decide(code(grant), challenge.challenge(), "42", browser(), true);

        assertEquals(Set.of("workbench"), reload(grant).getAuthorizedScopes());
    }

    @ParameterizedTest
    @ValueSource(longs = {600, 1800})
    void contextReportsPersistedConfirmationDeadlineForLongLivedGrant(long grantSeconds) {
        var grant = pending(grantSeconds);

        var challenge = lifecycle.approvalContext(code(grant), "42");

        long expectedExpiry = clock.instant().plusSeconds(Math.min(900, grantSeconds)).toEpochMilli();
        var stored = reload(grant);
        assertEquals(expectedExpiry, challenge.expiresAt().toEpochMilli());
        assertEquals(expectedExpiry,
                Long.parseLong((String) stored.getAttribute("workbench.approval.expires_at")));
        assertEquals(clock.instant().plusSeconds(grantSeconds).toEpochMilli(),
                stored.getToken(OAuth2DeviceCode.class).getToken().getExpiresAt().toEpochMilli());
        assertEquals(clock.instant().plusSeconds(grantSeconds).toEpochMilli(),
                stored.getToken(OAuth2UserCode.class).getToken().getExpiresAt().toEpochMilli());
    }

    @Test
    void expiredDeviceCodePreventsContextAndDecision() {
        var grant = pending();
        var challenge = lifecycle.approvalContext(code(grant), "42");
        clock.advance(601);
        assertThrows(WorkbenchCliAuthorizationException.class, () -> lifecycle.approvalContext(code(grant), "42"));
        assertThrows(WorkbenchCliAuthorizationException.class, () ->
                lifecycle.decide(code(grant), challenge.challenge(), "42", browser(), true));
    }

    @Test
    void successfulDecisionCannotBeReplayedOrReadAsPending() {
        var grant = pending();
        var challenge = lifecycle.approvalContext(code(grant), "42");
        lifecycle.decide(code(grant), challenge.challenge(), "42", browser(), true);
        assertThrows(WorkbenchCliAuthorizationException.class, () ->
                lifecycle.decide(code(grant), challenge.challenge(), "42", browser(), false));
        assertThrows(WorkbenchCliAuthorizationException.class, () -> lifecycle.approvalContext(code(grant), "42"));
        assertEquals(Set.of("workbench"), reload(grant).getAuthorizedScopes());
    }

    @Test
    void concurrentlyApprovingAndDenyingHasExactlyOneWinner() throws Exception {
        var grant = pending();
        var challenge = lifecycle.approvalContext(code(grant), "42");
        var start = new CyclicBarrier(2);
        try (var executor = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var approve = executor.submit(() -> compete(grant, challenge.challenge(), true, start));
            var deny = executor.submit(() -> compete(grant, challenge.challenge(), false, start));
            assertNotEquals(approve.get(15, TimeUnit.SECONDS), deny.get(15, TimeUnit.SECONDS));
        }
        assertTrue(reload(grant).getToken(OAuth2UserCode.class).isInvalidated());
        assertEquals(reload(grant).getAuthorizedScopes().isEmpty(),
                reload(grant).getToken(OAuth2DeviceCode.class).isInvalidated());
    }

    @Test
    void pollingIntervalAndSlowDownSurviveNewLifecycleInstances() {
        var grant = pending();
        assertEquals("authorization_pending", pollError(grant));
        assertEquals("slow_down", pollError(grant));
        lifecycle = new WorkbenchAuthorizationLifecycle(dataSource, clients, tokens, clock);
        clock.advance(9);
        assertEquals("slow_down", pollError(grant));
        assertEquals(15, Long.parseLong((String) reload(grant).getAttribute("workbench.poll.interval")));
        clock.advance(15);
        assertEquals("authorization_pending", pollError(grant));
    }

    @Test
    void firstPollMustWaitFiveSecondsAfterDeviceIssuance() {
        var grant = pending();
        var fresh = OAuth2Authorization.from(grant).token(new OAuth2DeviceCode(
                grant.getToken(OAuth2DeviceCode.class).getToken().getTokenValue(),
                clock.instant(), clock.instant().plusSeconds(600))).build();
        authorizations.save(fresh);
        assertEquals("slow_down", pollError(fresh));
        assertEquals(10, Long.parseLong((String) reload(fresh).getAttribute("workbench.poll.interval")));
        clock.advance(10);
        assertEquals("authorization_pending", pollError(fresh));
    }

    @Test
    void challengeCannotOutliveShorterDeviceExpiry() {
        var grant = pending();
        authorizations.save(OAuth2Authorization.from(grant).token(new OAuth2DeviceCode(
                grant.getToken(OAuth2DeviceCode.class).getToken().getTokenValue(),
                clock.instant().minusSeconds(5), clock.instant().plusSeconds(30))).build());
        var challenge = lifecycle.approvalContext(code(grant), "42");
        assertEquals(clock.instant().plusSeconds(30).toEpochMilli(), challenge.expiresAt().toEpochMilli());
        assertEquals(clock.instant().plusSeconds(30).toEpochMilli(),
                Long.parseLong((String) reload(grant).getAttribute("workbench.approval.expires_at")));
        clock.advance(30);
        assertThrows(WorkbenchCliAuthorizationException.class, () ->
                lifecycle.decide(code(grant), challenge.challenge(), "42", browser(), true));
    }

    @Test
    void deniedPollingKeepsAccessDeniedRatherThanSlowingDownTerminalState() {
        var grant = pending();
        var challenge = lifecycle.approvalContext(code(grant), "42");
        lifecycle.decide(code(grant), challenge.challenge(), "42", browser(), false);
        assertEquals("access_denied", pollError(grant));
        assertEquals("access_denied", pollError(grant));
    }

    @Test
    void approvedGrantExchangesAndLogoutCannotBeRevivedByOldChallenge() {
        var grant = pending();
        var challenge = lifecycle.approvalContext(code(grant), "42");
        lifecycle.decide(code(grant), challenge.challenge(), "42", browser(), true);
        var issued = (org.springframework.security.oauth2.server.authorization.authentication.OAuth2AccessTokenAuthenticationToken)
                lifecycle.pollDeviceCode(new OAuth2DeviceCodeAuthenticationToken(
                        grant.getToken(OAuth2DeviceCode.class).getToken().getTokenValue(), authenticatedClient, Map.of()));
        assertNotNull(issued.getRefreshToken());
        lifecycle.revoke(issued.getRefreshToken().getTokenValue(), authenticatedClient);
        assertThrows(WorkbenchCliAuthorizationException.class, () ->
                lifecycle.decide(code(grant), challenge.challenge(), "42", browser(), true));
        assertTrue(reload(grant).getAccessToken().isInvalidated());
        assertTrue(reload(grant).getRefreshToken().isInvalidated());
    }

    @Test
    void deviceExpiresAccordingToInjectedClockBeforeSystemClockPasses() {
        var grant = pending();
        clock.advance(601);
        assertEquals("expired_token", pollError(grant));
        assertTrue(reload(grant).getToken(OAuth2DeviceCode.class).isInvalidated());
        assertTrue(reload(grant).getToken(OAuth2UserCode.class).isInvalidated());
    }

    @Test
    void concurrentFirstPollsCommitOnePendingAndOneSlowDown() throws Exception {
        var grant = pending();
        var start = new CyclicBarrier(2);
        try (var executor = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> competingPoll(grant, start));
            var second = executor.submit(() -> competingPoll(grant, start));
            assertEquals(Set.of("authorization_pending", "slow_down"),
                    Set.of(first.get(15, TimeUnit.SECONDS), second.get(15, TimeUnit.SECONDS)));
        }
        assertEquals(10, Long.parseLong((String) reload(grant).getAttribute("workbench.poll.interval")));
    }

    private String competingPoll(OAuth2Authorization grant, CyclicBarrier start) throws Exception {
        start.await(10, TimeUnit.SECONDS);
        return pollError(grant);
    }

    private boolean compete(OAuth2Authorization grant, String challenge, boolean approve, CyclicBarrier start)
            throws Exception {
        start.await(10, TimeUnit.SECONDS);
        try {
            lifecycle.decide(code(grant), challenge, "42", browser(), approve);
            return true;
        } catch (WorkbenchCliAuthorizationException expected) {
            return false;
        }
    }

    private String pollError(OAuth2Authorization grant) {
        return assertThrows(OAuth2AuthenticationException.class, () -> lifecycle.pollDeviceCode(
                new OAuth2DeviceCodeAuthenticationToken(grant.getToken(OAuth2DeviceCode.class).getToken().getTokenValue(),
                        authenticatedClient, Map.of()))).getError().getErrorCode();
    }

    private Authentication browser() {
        var browser = UsernamePasswordAuthenticationToken.authenticated("real-member", "browser-secret",
                List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_ADMIN")));
        browser.setDetails(42);
        return browser;
    }

    private OAuth2Authorization pending() {
        return pending(600);
    }

    private OAuth2Authorization pending(long grantSeconds) {
        Instant now = clock.instant();
        var grant = OAuth2Authorization.withRegisteredClient(client).principalName("anonymous-device")
                .authorizationGrantType(AuthorizationGrantType.DEVICE_CODE)
                .token(new OAuth2DeviceCode(UUID.randomUUID().toString(), now.minusSeconds(5), now.plusSeconds(grantSeconds)))
                .token(new OAuth2UserCode(UUID.randomUUID().toString(), now.minusSeconds(1), now.plusSeconds(grantSeconds))).build();
        createdAuthorizationIds.add(grant.getId());
        authorizations.save(grant);
        return grant;
    }

    private String code(OAuth2Authorization grant) {
        return grant.getToken(OAuth2UserCode.class).getToken().getTokenValue();
    }

    private OAuth2Authorization reload(OAuth2Authorization grant) {
        return newStore().findById(grant.getId());
    }

    private JdbcOAuth2AuthorizationService newStore() {
        return new JdbcOAuth2AuthorizationService(new JdbcTemplate(dataSource), clients);
    }

    private static String requiredEnvironment(String name) {
        String value = System.getenv(name);
        assertNotNull(value, name + " is required");
        assertFalse(value.isBlank(), name + " must not be blank");
        return value;
    }

    private static final class MutableClock extends Clock {
        private Instant now = Instant.now();
        void advance(long seconds) { now = now.plusSeconds(seconds); }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    }
}
