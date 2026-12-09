package club.boyuan.official.web.authorization;

import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import java.util.Set;
import org.springframework.security.authentication.AuthenticationProvider;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2ErrorCodes;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2ClientAuthenticationToken;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClientRepository;
import org.springframework.security.web.authentication.AuthenticationConverter;

/** 固定公开客户端的严格表单适配器；私有标记防止默认 PKCE converter 借用 NONE 认证。 */
final class WorkbenchCliPublicClientAuthentication implements AuthenticationConverter, AuthenticationProvider {
    private final RegisteredClientRepository clients;

    WorkbenchCliPublicClientAuthentication(RegisteredClientRepository clients) { this.clients = clients; }

    @Override
    public Authentication convert(HttpServletRequest request) {
        if (request.getQueryString() != null || request.getHeader("Authorization") != null
                || request.getContentType() == null
                || !"application/x-www-form-urlencoded".equalsIgnoreCase(request.getContentType().split(";", 2)[0].trim())) {
            throw invalidClient();
        }
        String path = request.getServletPath().isEmpty() ? request.getRequestURI() : request.getServletPath();
        Set<String> allowed;
        if ("/oauth2/device_authorization".equals(path)) {
            allowed = Set.of("client_id", "scope");
        } else if ("/oauth2/revoke".equals(path)) {
            allowed = Set.of("client_id", "token", "token_type_hint");
        } else {
            String[] grants = request.getParameterValues("grant_type");
            if (grants == null || grants.length != 1) throw invalidClient();
            if (AuthorizationGrantType.DEVICE_CODE.getValue().equals(grants[0])) {
                allowed = Set.of("client_id", "grant_type", "device_code");
            } else if ("refresh_token".equals(grants[0])) {
                allowed = Set.of("client_id", "grant_type", "refresh_token", "scope");
            } else {
                throw new OAuth2AuthenticationException(OAuth2ErrorCodes.UNSUPPORTED_GRANT_TYPE);
            }
        }
        for (var parameter : request.getParameterMap().entrySet()) {
            if (!allowed.contains(parameter.getKey()) || parameter.getValue().length != 1) throw invalidClient();
        }
        if (!"workbench-cli".equals(request.getParameter("client_id"))) throw invalidClient();
        return new PublicRequest();
    }

    @Override
    public Authentication authenticate(Authentication authentication) {
        var client = clients.findByClientId(authentication.getName());
        if (client == null || !client.getClientAuthenticationMethods().equals(Set.of(ClientAuthenticationMethod.NONE))) {
            throw invalidClient();
        }
        return new OAuth2ClientAuthenticationToken(client, ClientAuthenticationMethod.NONE, null);
    }

    @Override
    public boolean supports(Class<?> authentication) { return PublicRequest.class.equals(authentication); }

    private static OAuth2AuthenticationException invalidClient() {
        return new OAuth2AuthenticationException(OAuth2ErrorCodes.INVALID_CLIENT);
    }

    private static final class PublicRequest extends OAuth2ClientAuthenticationToken {
        private PublicRequest() { super("workbench-cli", ClientAuthenticationMethod.NONE, null, Map.of()); }
    }
}
