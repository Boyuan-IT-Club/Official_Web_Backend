package club.boyuan.official.web.authorization;

import java.security.Principal;
import java.time.Instant;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2DeviceCode;
import org.springframework.security.oauth2.core.OAuth2UserCode;
import org.springframework.security.oauth2.server.authorization.InMemoryOAuth2AuthorizationService;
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
import org.springframework.security.oauth2.server.authorization.client.RegisteredClient;
import org.springframework.security.oauth2.server.authorization.context.AuthorizationServerContext;
import org.springframework.security.oauth2.server.authorization.context.AuthorizationServerContextHolder;
import org.springframework.security.oauth2.server.authorization.settings.AuthorizationServerSettings;
import org.springframework.security.oauth2.server.authorization.settings.OAuth2TokenFormat;
import org.springframework.security.oauth2.server.authorization.settings.TokenSettings;
import org.springframework.security.oauth2.server.authorization.token.DelegatingOAuth2TokenGenerator;
import org.springframework.security.oauth2.server.authorization.token.OAuth2AccessTokenGenerator;
import org.springframework.security.oauth2.server.authorization.token.OAuth2RefreshTokenGenerator;
import org.springframework.security.oauth2.server.authorization.web.authentication.PublicClientAuthenticationConverter;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 探测框架默认协议能力；内存存储结果不代表数据库并发或浏览器批准已通过。 */
class AuthorizationServerCapabilityTest {

    private static final String DEVICE_CODE = "probe-device-code";
    private static final String USER_CODE = "PROB-E123";
    private final InMemoryOAuth2AuthorizationService authorizations = new InMemoryOAuth2AuthorizationService();
    private final RegisteredClient client = RegisteredClient.withId("probe-client-registration")
            .clientId("workbench-cli")
            .clientAuthenticationMethod(ClientAuthenticationMethod.NONE)
            .authorizationGrantType(AuthorizationGrantType.DEVICE_CODE)
            .authorizationGrantType(AuthorizationGrantType.REFRESH_TOKEN)
            .scope("workbench")
            .tokenSettings(TokenSettings.builder().accessTokenFormat(OAuth2TokenFormat.REFERENCE)
                    .reuseRefreshTokens(false).build())
            .build();
    private final OAuth2ClientAuthenticationToken authenticatedClient =
            new OAuth2ClientAuthenticationToken(client, ClientAuthenticationMethod.NONE, null);
    private final DelegatingOAuth2TokenGenerator tokens = new DelegatingOAuth2TokenGenerator(
            new OAuth2AccessTokenGenerator(), new OAuth2RefreshTokenGenerator());
    private final OAuth2DeviceCodeAuthenticationProvider deviceProvider =
            new OAuth2DeviceCodeAuthenticationProvider(authorizations, tokens);

    @BeforeEach
    void configureIssuerContext() {
        AuthorizationServerContext context = mock(AuthorizationServerContext.class);
        when(context.getIssuer()).thenReturn("https://authorization.example.test");
        when(context.getAuthorizationServerSettings()).thenReturn(AuthorizationServerSettings.builder()
                .issuer("https://authorization.example.test").build());
        AuthorizationServerContextHolder.setContext(context);
    }

    @AfterEach
    void clearIssuerContext() {
        AuthorizationServerContextHolder.resetContext();
    }

    @Test
    void defaultPublicClientConverterDoesNotAuthenticateDeviceAuthorizationRequest() {
        MockHttpServletRequest request = formRequest("/oauth2/device_authorization");
        request.addParameter("scope", "workbench");

        assertNull(new PublicClientAuthenticationConverter().convert(request));
    }

    @Test
    void defaultPublicClientConverterDoesNotAuthenticateDeviceTokenRequest() {
        MockHttpServletRequest request = formRequest("/oauth2/token");
        request.addParameter("grant_type", AuthorizationGrantType.DEVICE_CODE.getValue());
        request.addParameter("device_code", DEVICE_CODE);

        assertNull(new PublicClientAuthenticationConverter().convert(request));
    }

    @Test
    void defaultPublicClientConverterDoesNotAuthenticateRefreshRequest() {
        MockHttpServletRequest request = formRequest("/oauth2/token");
        request.addParameter("grant_type", "refresh_token");
        request.addParameter("refresh_token", "held-refresh-token");

        assertNull(new PublicClientAuthenticationConverter().convert(request));
    }

    @Test
    void defaultPublicClientConverterDoesNotAuthenticateRevocationRequest() {
        MockHttpServletRequest request = formRequest("/oauth2/revoke");
        request.addParameter("token", "held-refresh-token");
        request.addParameter("token_type_hint", "refresh_token");

        assertNull(new PublicClientAuthenticationConverter().convert(request));
    }

    @Test
    void defaultPublicClientConverterExtractsPkceClientAuthentication() {
        MockHttpServletRequest request = formRequest("/oauth2/token");
        request.addParameter("grant_type", "authorization_code");
        request.addParameter("code", "authorization-code");
        request.addParameter("code_verifier", "proof-key-verifier");

        OAuth2ClientAuthenticationToken result = (OAuth2ClientAuthenticationToken)
                new PublicClientAuthenticationConverter().convert(request);

        assertNotNull(result);
        assertEquals("workbench-cli", result.getPrincipal());
        assertEquals(ClientAuthenticationMethod.NONE, result.getClientAuthenticationMethod());
        assertFalse(result.isAuthenticated());
    }

    @Test
    void approvedDeviceGrantIssuesOpaqueAccessAndRefreshToAuthenticatedPublicClient() {
        saveApprovedDeviceGrant();

        OAuth2AccessTokenAuthenticationToken result = exchangeDeviceCode();

        assertNotNull(result.getRefreshToken());
        assertNotNull(authorizations.findByToken(result.getAccessToken().getTokenValue(), OAuth2TokenType.ACCESS_TOKEN));
        assertNotNull(authorizations.findByToken(result.getRefreshToken().getTokenValue(), OAuth2TokenType.REFRESH_TOKEN));
        assertEquals(ClientAuthenticationMethod.NONE, authenticatedClient.getClientAuthenticationMethod());
    }

    @Test
    void pendingDeviceGrantDoesNotIssueTokens() {
        OAuth2Authorization pending = pendingDeviceGrant(Instant.now().plusSeconds(300)).build();
        authorizations.save(pending);

        OAuth2AuthenticationException error = assertThrows(OAuth2AuthenticationException.class, this::exchangeDeviceCode);

        assertEquals("authorization_pending", error.getError().getErrorCode());
        assertNull(authorizations.findById(pending.getId()).getAccessToken());
    }

    @Test
    void deniedDeviceGrantDoesNotIssueTokens() {
        OAuth2Authorization denied = pendingDeviceGrant(Instant.now().plusSeconds(300))
                .invalidate(userCode()).invalidate(deviceCode(Instant.now().plusSeconds(300))).build();
        authorizations.save(denied);

        OAuth2AuthenticationException error = assertThrows(OAuth2AuthenticationException.class, this::exchangeDeviceCode);

        assertEquals("access_denied", error.getError().getErrorCode());
        assertNull(authorizations.findById(denied.getId()).getAccessToken());
    }

    @Test
    void expiredDeviceGrantIsRejectedAndInvalidated() {
        OAuth2Authorization expired = pendingDeviceGrant(Instant.now().minusSeconds(60)).build();
        authorizations.save(expired);

        OAuth2AuthenticationException error = assertThrows(OAuth2AuthenticationException.class, this::exchangeDeviceCode);

        assertEquals("expired_token", error.getError().getErrorCode());
        assertTrue(authorizations.findById(expired.getId()).getToken(OAuth2DeviceCode.class).isInvalidated());
    }

    @Test
    void approvedDeviceCodeCannotBeExchangedTwice() {
        saveApprovedDeviceGrant();
        OAuth2AccessTokenAuthenticationToken first = exchangeDeviceCode();

        OAuth2AuthenticationException error = assertThrows(OAuth2AuthenticationException.class, this::exchangeDeviceCode);

        assertEquals("access_denied", error.getError().getErrorCode());
        assertNotNull(authorizations.findByToken(first.getRefreshToken().getTokenValue(), OAuth2TokenType.REFRESH_TOKEN));
    }

    @Test
    void refreshRotationReplacesOldTokenWithoutRevokingReplacementOnReplay() {
        saveApprovedDeviceGrant();
        OAuth2AccessTokenAuthenticationToken initial = exchangeDeviceCode();
        OAuth2RefreshTokenAuthenticationProvider provider = new OAuth2RefreshTokenAuthenticationProvider(authorizations, tokens);
        OAuth2RefreshTokenAuthenticationToken request = new OAuth2RefreshTokenAuthenticationToken(
                initial.getRefreshToken().getTokenValue(), authenticatedClient, Set.of(), Map.of());

        OAuth2AccessTokenAuthenticationToken rotated = (OAuth2AccessTokenAuthenticationToken) provider.authenticate(request);
        OAuth2AuthenticationException replayError = assertThrows(OAuth2AuthenticationException.class,
                () -> provider.authenticate(request));

        assertNotEquals(initial.getRefreshToken().getTokenValue(), rotated.getRefreshToken().getTokenValue());
        assertNull(authorizations.findByToken(initial.getRefreshToken().getTokenValue(), OAuth2TokenType.REFRESH_TOKEN));
        assertEquals("invalid_grant", replayError.getError().getErrorCode());
        assertTrue(authorizations.findByToken(rotated.getRefreshToken().getTokenValue(), OAuth2TokenType.REFRESH_TOKEN)
                .getRefreshToken().isActive());
    }

    @Test
    void revokingRefreshTokenAlsoInvalidatesCurrentAccessToken() {
        saveApprovedDeviceGrant();
        OAuth2AccessTokenAuthenticationToken issued = exchangeDeviceCode();

        new OAuth2TokenRevocationAuthenticationProvider(authorizations).authenticate(
                new OAuth2TokenRevocationAuthenticationToken(issued.getRefreshToken().getTokenValue(),
                        authenticatedClient, "refresh_token"));

        OAuth2Authorization revoked = authorizations.findByToken(issued.getRefreshToken().getTokenValue(), OAuth2TokenType.REFRESH_TOKEN);
        assertTrue(revoked.getRefreshToken().isInvalidated());
        assertTrue(revoked.getAccessToken().isInvalidated());
    }

    @Test
    void revokingAccessTokenLeavesRefreshTokenActive() {
        saveApprovedDeviceGrant();
        OAuth2AccessTokenAuthenticationToken issued = exchangeDeviceCode();

        new OAuth2TokenRevocationAuthenticationProvider(authorizations).authenticate(
                new OAuth2TokenRevocationAuthenticationToken(issued.getAccessToken().getTokenValue(),
                        authenticatedClient, "access_token"));

        OAuth2Authorization revoked = authorizations.findByToken(issued.getRefreshToken().getTokenValue(), OAuth2TokenType.REFRESH_TOKEN);
        assertTrue(revoked.getAccessToken().isInvalidated());
        assertTrue(revoked.getRefreshToken().isActive());
    }

    private MockHttpServletRequest formRequest(String path) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", path);
        request.setContentType("application/x-www-form-urlencoded");
        request.addParameter("client_id", "workbench-cli");
        return request;
    }

    private OAuth2Authorization.Builder pendingDeviceGrant(Instant expiresAt) {
        return OAuth2Authorization.withRegisteredClient(client)
                .principalName("member@example.test")
                .authorizationGrantType(AuthorizationGrantType.DEVICE_CODE)
                .authorizedScopes(Set.of("workbench"))
                .attribute(Principal.class.getName(), UsernamePasswordAuthenticationToken.authenticated(
                        "member@example.test", null, Set.of()))
                .token(deviceCode(expiresAt)).token(userCode());
    }

    private OAuth2DeviceCode deviceCode(Instant expiresAt) {
        return new OAuth2DeviceCode(DEVICE_CODE, Instant.now().minusSeconds(600), expiresAt);
    }

    private OAuth2UserCode userCode() {
        return new OAuth2UserCode(USER_CODE, Instant.now().minusSeconds(600), Instant.now().plusSeconds(300));
    }

    private void saveApprovedDeviceGrant() {
        // 批准入口尚未接入；这里只构造框架批准后的状态，避免把 provider 探针误报为浏览器验收。
        authorizations.save(pendingDeviceGrant(Instant.now().plusSeconds(300)).invalidate(userCode()).build());
    }

    private OAuth2AccessTokenAuthenticationToken exchangeDeviceCode() {
        return (OAuth2AccessTokenAuthenticationToken) deviceProvider.authenticate(
                new OAuth2DeviceCodeAuthenticationToken(DEVICE_CODE, authenticatedClient, Map.of()));
    }
}
