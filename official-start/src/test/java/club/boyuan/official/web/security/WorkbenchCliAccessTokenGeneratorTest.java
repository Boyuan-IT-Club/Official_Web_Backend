package club.boyuan.official.web.security;

import club.boyuan.official.web.authorization.WorkbenchCliAccessTokenGenerator;
import java.time.Duration;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;
import org.springframework.security.oauth2.server.authorization.OAuth2TokenType;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClient;
import org.springframework.security.oauth2.server.authorization.token.DefaultOAuth2TokenContext;
import org.springframework.security.oauth2.server.authorization.settings.AuthorizationServerSettings;
import org.springframework.security.oauth2.server.authorization.settings.OAuth2TokenFormat;
import org.springframework.security.oauth2.server.authorization.settings.TokenSettings;
import org.springframework.security.oauth2.server.authorization.context.AuthorizationServerContext;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class WorkbenchCliAccessTokenGeneratorTest {
    @Test void prefixesOnlyFrameworkAccessTokenAndPreservesConfiguredLifetimeAndScope() {
        var generator = new WorkbenchCliAccessTokenGenerator();
        var context = context(OAuth2TokenType.ACCESS_TOKEN);
        var token = generator.generate(context);
        assertNotNull(token);
        assertTrue(token.getTokenValue().startsWith("wbcli_"));
        assertEquals(Duration.ofMinutes(7), Duration.between(token.getIssuedAt(), token.getExpiresAt()));
        assertEquals(Set.of("workbench"), token.getScopes());
        assertNotEquals(token.getTokenValue(), generator.generate(context).getTokenValue());
    }

    @Test void doesNotGenerateRefreshTokens() {
        assertNull(new WorkbenchCliAccessTokenGenerator().generate(context(OAuth2TokenType.REFRESH_TOKEN)));
    }

    private static DefaultOAuth2TokenContext context(OAuth2TokenType type) {
        var client = RegisteredClient.withId("client-record").clientId("workbench-cli")
                .clientAuthenticationMethod(ClientAuthenticationMethod.NONE)
                .authorizationGrantType(AuthorizationGrantType.DEVICE_CODE).scope("workbench")
                .tokenSettings(TokenSettings.builder().accessTokenFormat(OAuth2TokenFormat.REFERENCE)
                        .accessTokenTimeToLive(Duration.ofMinutes(7)).build()).build();
        var server = mock(AuthorizationServerContext.class);
        when(server.getIssuer()).thenReturn("https://official.example.test");
        when(server.getAuthorizationServerSettings()).thenReturn(AuthorizationServerSettings.builder().build());
        return DefaultOAuth2TokenContext.builder().registeredClient(client).tokenType(type)
                .authorizedScopes(Set.of("workbench"))
                .principal(new org.springframework.security.authentication.UsernamePasswordAuthenticationToken("username", null))
                .authorizationServerContext(server).authorizationGrantType(AuthorizationGrantType.DEVICE_CODE).build();
    }
}
