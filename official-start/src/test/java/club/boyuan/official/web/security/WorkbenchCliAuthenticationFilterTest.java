package club.boyuan.official.web.security;

import club.boyuan.official.domain.organization.service.WorkbenchMembershipService;
import jakarta.servlet.FilterChain;
import java.time.Instant;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.security.oauth2.server.authorization.JdbcOAuth2AuthorizationService;
import org.springframework.security.oauth2.server.authorization.OAuth2Authorization;
import org.springframework.security.oauth2.server.authorization.OAuth2TokenType;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClient;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClientRepository;
import org.springframework.security.oauth2.server.authorization.settings.OAuth2TokenFormat;
import org.springframework.security.oauth2.server.authorization.settings.TokenSettings;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class WorkbenchCliAuthenticationFilterTest {
    private static final String TOKEN = "wbcli_currentAccess";
    private final WorkbenchCliSecurityConfiguration properties = new WorkbenchCliSecurityConfiguration();
    private final JdbcOAuth2AuthorizationService authorizations = mock(JdbcOAuth2AuthorizationService.class);
    private final RegisteredClientRepository clients = mock(RegisteredClientRepository.class);
    private final WorkbenchMembershipService membership = mock(WorkbenchMembershipService.class);
    private final ObjectProvider<JdbcOAuth2AuthorizationService> authorizationProvider = mock(ObjectProvider.class);
    private final ObjectProvider<RegisteredClientRepository> clientProvider = mock(ObjectProvider.class);
    private final WorkbenchCliAuthenticationFilter filter = new WorkbenchCliAuthenticationFilter(
            properties, authorizationProvider, clientProvider, membership);
    private final RegisteredClient client = RegisteredClient.withId("opaque-registration-id")
            .clientId("workbench-cli").clientAuthenticationMethod(ClientAuthenticationMethod.NONE)
            .authorizationGrantType(AuthorizationGrantType.DEVICE_CODE).authorizationGrantType(AuthorizationGrantType.REFRESH_TOKEN)
            .scope("workbench")
            .tokenSettings(TokenSettings.builder().accessTokenFormat(OAuth2TokenFormat.REFERENCE).reuseRefreshTokens(false).build()).build();

    @AfterEach void clearContext() { SecurityContextHolder.clearContext(); }

    @Test void disabledAuthenticationDoesNotReadAuthorizationStorage() throws Exception {
        var response = execute(request("GET", "/api/workbench/access-context"), mock(FilterChain.class));
        assertEquals(401, response.getStatus());
        verifyNoInteractions(authorizationProvider, clientProvider, authorizations, membership);
    }

    @Test void authenticatesRealUsernameAndGrantWithoutInheritedAdminAuthorities() throws Exception {
        enable();
        when(membership.accessContext()).thenAnswer(invocation -> {
            assertEquals("actual-username", SecurityContextHolder.getContext().getAuthentication().getName());
            return access(true);
        });
        var original = SecurityContextHolder.getContext();
        original.setAuthentication(new UsernamePasswordAuthenticationToken("previous", null));
        var response = execute(request("GET", "/api/workbench/access-context"), (req, res) -> {
            var authentication = (WorkbenchCliAuthentication) SecurityContextHolder.getContext().getAuthentication();
            assertEquals("actual-username", authentication.getName());
            assertEquals("grant-id", authentication.getGrantId());
            assertEquals(42, authentication.getDetails());
            assertEquals(Set.of("workbench:access"), authentication.getAuthorities().stream()
                    .map(authority -> authority.getAuthority()).collect(java.util.stream.Collectors.toSet()));
        });
        assertEquals(200, response.getStatus());
        assertSame(original, SecurityContextHolder.getContext());
        assertEquals("previous", original.getAuthentication().getName());
    }

    @Test void recalculatesMembershipOnEachRequest() throws Exception {
        enable();
        when(membership.accessContext()).thenReturn(access(true), access(false));
        assertEquals(200, execute(request("GET", "/api/workbench/access-context"), mock(FilterChain.class)).getStatus());
        assertEquals(401, execute(request("GET", "/api/workbench/access-context"), mock(FilterChain.class)).getStatus());
        verify(membership, times(2)).accessContext();
    }

    @ParameterizedTest
    @ValueSource(strings = {"/api/auth/me", "/api/cli/approve", "/api/users", "/api/internal/workbench/dev-members",
            "/api/workbench/access-context/", "/api/workbench/access%2dcontext", "/api/workbench/../auth/me",
            "/api/workbench/access-context;x=1", "//api/workbench/access-context"})
    void rejectsOtherPathsBeforeStorageLookup(String path) throws Exception {
        properties.setEnabled(true);
        assertEquals(403, execute(request("GET", path), mock(FilterChain.class)).getStatus());
        verifyNoInteractions(authorizationProvider, membership);
    }

    @ParameterizedTest
    @ValueSource(strings = {"POST", "PATCH", "HEAD", "OPTIONS", "DELETE", "PUT"})
    void rejectsUnlistedMethods(String method) throws Exception {
        properties.setEnabled(true);
        assertEquals(403, execute(request(method, "/api/workbench/access-context"), mock(FilterChain.class)).getStatus());
        verifyNoInteractions(authorizationProvider);
    }

    @Test void rejectsRepeatedAuthorization() throws Exception {
        var request = request("GET", "/api/workbench/access-context");
        request.addHeader("Authorization", "Bearer jwt-token");
        assertEquals(401, execute(request, mock(FilterChain.class)).getStatus());
        verifyNoInteractions(authorizationProvider);
    }

    @Test void rejectsQueryTokenAndMixedServiceCredential() throws Exception {
        var query = request("GET", "/api/workbench/access-context");
        query.addParameter("access_token", TOKEN);
        var mixed = request("GET", "/api/workbench/access-context");
        mixed.addHeader("X-Service-Token", "internal-service");
        properties.setEnabled(true);
        assertEquals(401, execute(query, mock(FilterChain.class)).getStatus());
        assertEquals(401, execute(mixed, mock(FilterChain.class)).getStatus());
        verifyNoInteractions(authorizationProvider);
    }

    @ParameterizedTest
    @ValueSource(strings = {"Bearer wbcli_currentAccess, Bearer jwt", "Bearer  wbcli_currentAccess", "bearer wbcli_currentAccess",
            "Bearer wbcli_currentAccess ", "Bearer wbcli_currentAccess\t"})
    void rejectsMalformedCliAuthorization(String value) throws Exception {
        var request = request("GET", "/api/workbench/access-context");
        request.removeHeader("Authorization");
        request.addHeader("Authorization", value);
        properties.setEnabled(true);
        assertEquals(401, execute(request, mock(FilterChain.class)).getStatus());
        verifyNoInteractions(authorizationProvider);
    }

    @Test void refusesMissingProductionStorageBeans() throws Exception {
        properties.setEnabled(true);
        assertEquals(401, execute(request("GET", "/api/workbench/access-context"), mock(FilterChain.class)).getStatus());
        verifyNoInteractions(authorizations, membership);
    }

    @Test void doesNotClassifyPrefixInsideAWebBearerAsCli() throws Exception {
        var request = request("GET", "/api/workbench/access-context");
        request.removeHeader("Authorization");
        request.addHeader("Authorization", "Bearer header.payload_wbcli_embedded.signature");
        FilterChain chain = mock(FilterChain.class);
        assertEquals(200, execute(request, chain).getStatus());
        verify(chain).doFilter(eq(request), any());
        verifyNoInteractions(authorizationProvider, membership);
    }

    @Test void doesNotTreatRefreshOrUnknownValueAsAccess() throws Exception {
        enable();
        when(authorizations.findByToken(TOKEN, OAuth2TokenType.ACCESS_TOKEN)).thenReturn(null);
        assertEquals(401, execute(request("GET", "/api/workbench/access-context"), mock(FilterChain.class)).getStatus());
        verify(authorizations).findByToken(TOKEN, OAuth2TokenType.ACCESS_TOKEN);
        verifyNoInteractions(membership);
    }

    @Test void rejectsGrantWithoutImmutableAccountBinding() throws Exception {
        enable();
        var grant = authorizations.findByToken(TOKEN, OAuth2TokenType.ACCESS_TOKEN);
        when(authorizations.findByToken(TOKEN, OAuth2TokenType.ACCESS_TOKEN)).thenReturn(
                OAuth2Authorization.from(grant).attributes(attributes -> attributes.remove(
                        WorkbenchCliAuthentication.ACCOUNT_ID_ATTRIBUTE)).build());
        assertEquals(401, execute(request("GET", "/api/workbench/access-context"), mock(FilterChain.class)).getStatus());
        verifyNoInteractions(membership);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "0", "01", "-42", "+42", "42 ", "2147483648", "99999999999999999999"})
    void rejectsMalformedImmutableAccountId(String id) throws Exception {
        enable();
        var grant = authorizations.findByToken(TOKEN, OAuth2TokenType.ACCESS_TOKEN);
        when(authorizations.findByToken(TOKEN, OAuth2TokenType.ACCESS_TOKEN)).thenReturn(
                OAuth2Authorization.from(grant).attribute(WorkbenchCliAuthentication.ACCOUNT_ID_ATTRIBUTE, id).build());
        assertEquals(401, execute(request("GET", "/api/workbench/access-context"), mock(FilterChain.class)).getStatus());
        verifyNoInteractions(membership);
    }

    @Test void rejectsNonStringImmutableAccountId() throws Exception {
        enable();
        var grant = authorizations.findByToken(TOKEN, OAuth2TokenType.ACCESS_TOKEN);
        when(authorizations.findByToken(TOKEN, OAuth2TokenType.ACCESS_TOKEN)).thenReturn(
                OAuth2Authorization.from(grant).attribute(WorkbenchCliAuthentication.ACCOUNT_ID_ATTRIBUTE, 42).build());
        assertEquals(401, execute(request("GET", "/api/workbench/access-context"), mock(FilterChain.class)).getStatus());
        verifyNoInteractions(membership);
    }

    @Test void rejectsOldGrantWhenItsUsernameHasBeenReusedByAnotherAccount() throws Exception {
        enable();
        when(membership.accessContext()).thenReturn(
                new WorkbenchMembershipService.AccessContext("43", "新账号姓名", true, true, true, "1", false));
        FilterChain chain = mock(FilterChain.class);
        assertEquals(401, execute(request("GET", "/api/workbench/access-context"), chain).getStatus());
        verifyNoInteractions(chain);
    }

    @Test void restoresContextWhenBusinessHandlerFailsWithoutChangingFailureToUnauthorized() {
        enable();
        var original = SecurityContextHolder.getContext();
        IllegalStateException failure = new IllegalStateException("business failure");
        assertSame(failure, assertThrows(IllegalStateException.class,
                () -> execute(request("GET", "/api/workbench/access-context"), (req, res) -> { throw failure; })));
        assertSame(original, SecurityContextHolder.getContext());
    }

    private void enable() {
        properties.setEnabled(true);
        when(authorizationProvider.getIfAvailable()).thenReturn(authorizations);
        when(clientProvider.getIfAvailable()).thenReturn(clients);
        when(clients.findById(client.getId())).thenReturn(client);
        when(authorizations.findByToken(TOKEN, OAuth2TokenType.ACCESS_TOKEN)).thenReturn(OAuth2Authorization.withRegisteredClient(client)
                .id("grant-id").principalName("actual-username").authorizationGrantType(AuthorizationGrantType.DEVICE_CODE)
                .attribute(WorkbenchCliAuthentication.ACCOUNT_ID_ATTRIBUTE, "42")
                .authorizedScopes(Set.of("workbench"))
                .accessToken(new OAuth2AccessToken(OAuth2AccessToken.TokenType.BEARER, TOKEN,
                        Instant.now().minusSeconds(10), Instant.now().plusSeconds(600), Set.of("workbench"))).build());
        when(membership.accessContext()).thenReturn(access(true));
    }

    private static WorkbenchMembershipService.AccessContext access(boolean allowed) {
        return new WorkbenchMembershipService.AccessContext("42", "展示姓名", true, allowed, false, "1", false);
    }

    private static MockHttpServletRequest request(String method, String path) {
        var request = new MockHttpServletRequest(method, path);
        request.setServletPath(path);
        request.addHeader("Authorization", "Bearer " + TOKEN);
        return request;
    }

    private MockHttpServletResponse execute(MockHttpServletRequest request, FilterChain chain) throws Exception {
        var response = new MockHttpServletResponse();
        filter.doFilter(request, response, chain);
        return response;
    }
}
