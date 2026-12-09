package club.boyuan.official.web.security;

import club.boyuan.official.domain.organization.error.WorkbenchMembershipException;
import club.boyuan.official.domain.organization.service.WorkbenchMembershipService;
import club.boyuan.official.web.authorization.WorkbenchCliAccessTokenGenerator;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Instant;
import java.util.Collections;
import java.util.Set;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;
import org.springframework.security.oauth2.server.authorization.JdbcOAuth2AuthorizationService;
import org.springframework.security.oauth2.server.authorization.OAuth2Authorization;
import org.springframework.security.oauth2.server.authorization.OAuth2TokenType;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClientRepository;
import org.springframework.security.oauth2.server.authorization.settings.OAuth2TokenFormat;
import org.springframework.web.filter.OncePerRequestFilter;

/** CLI opaque access 的唯一认证入口；每次请求重算资格，默认关闭且不触碰授权存储。 */
public final class WorkbenchCliAuthenticationFilter extends OncePerRequestFilter {
    private static final java.util.regex.Pattern CLI_BEARER =
            java.util.regex.Pattern.compile("^\\s*(?i:Bearer)\\s+" + WorkbenchCliAccessTokenGenerator.PREFIX);
    private final WorkbenchCliSecurityConfiguration properties;
    private final ObjectProvider<JdbcOAuth2AuthorizationService> authorizations;
    private final ObjectProvider<RegisteredClientRepository> clients;
    private final WorkbenchMembershipService membership;

    public WorkbenchCliAuthenticationFilter(WorkbenchCliSecurityConfiguration properties,
            ObjectProvider<JdbcOAuth2AuthorizationService> authorizations,
            ObjectProvider<RegisteredClientRepository> clients, WorkbenchMembershipService membership) {
        this.properties = properties;
        this.authorizations = authorizations;
        this.clients = clients;
        this.membership = membership;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        var headers = Collections.list(request.getHeaders("Authorization"));
        boolean cli = headers.stream().anyMatch(value -> CLI_BEARER.matcher(value).find());
        boolean queryToken = request.getParameterMap().containsKey("access_token");
        if (headers.size() > 1 || queryToken || (!headers.isEmpty() && headers.getFirst().contains(","))) {
            WorkbenchCliResponses.reject(response, HttpServletResponse.SC_UNAUTHORIZED);
            return;
        }
        if (!cli) {
            chain.doFilter(request, response);
            return;
        }
        String header = headers.getFirst();
        if (!properties.isEnabled() || request.getDispatcherType() != DispatcherType.REQUEST
                || !header.matches("Bearer wbcli_[A-Za-z0-9_-]+")
                || request.getHeader(ServiceTokenAuthenticationFilter.SERVICE_TOKEN_HEADER) != null) {
            WorkbenchCliResponses.reject(response, HttpServletResponse.SC_UNAUTHORIZED);
            return;
        }
        if (!WorkbenchCliRequestPolicy.allows(request)) {
            WorkbenchCliResponses.reject(response, HttpServletResponse.SC_FORBIDDEN);
            return;
        }
        var previous = SecurityContextHolder.getContext();
        var context = SecurityContextHolder.createEmptyContext();
        SecurityContextHolder.setContext(context);
        try {
            WorkbenchCliAuthentication authenticated = authenticate(header.substring(7));
            if (authenticated == null) {
                WorkbenchCliResponses.reject(response, HttpServletResponse.SC_UNAUTHORIZED);
                return;
            }
            context.setAuthentication(authenticated);
            chain.doFilter(request, response);
        } finally {
            SecurityContextHolder.setContext(previous);
        }
    }

    private WorkbenchCliAuthentication authenticate(String value) {
        JdbcOAuth2AuthorizationService service = authorizations.getIfAvailable();
        RegisteredClientRepository repository = clients.getIfAvailable();
        if (service == null || repository == null) return null;
        OAuth2Authorization grant = service.findByToken(value, OAuth2TokenType.ACCESS_TOKEN);
        if (grant == null || grant.getPrincipalName() == null || grant.getPrincipalName().isBlank()
                || !grant.getAuthorizedScopes().equals(Set.of("workbench"))) return null;
        Object accountId = grant.getAttribute(WorkbenchCliAuthentication.ACCOUNT_ID_ATTRIBUTE);
        if (!(accountId instanceof String boundAccountId) || !boundAccountId.matches("[1-9][0-9]{0,9}")
                || Long.parseLong(boundAccountId) > Integer.MAX_VALUE) return null;
        var client = repository.findById(grant.getRegisteredClientId());
        if (client == null || !"workbench-cli".equals(client.getClientId())
                || !client.getScopes().equals(Set.of("workbench"))
                || !client.getClientAuthenticationMethods().equals(Set.of(ClientAuthenticationMethod.NONE))
                || !client.getAuthorizationGrantTypes().equals(
                        Set.of(AuthorizationGrantType.DEVICE_CODE, AuthorizationGrantType.REFRESH_TOKEN))
                || client.getTokenSettings().isReuseRefreshTokens()
                || !OAuth2TokenFormat.REFERENCE.equals(client.getTokenSettings().getAccessTokenFormat())) return null;
        var current = grant.getAccessToken();
        Instant now = Instant.now();
        if (current == null || !current.isActive() || !value.equals(current.getToken().getTokenValue())
                || !OAuth2AccessToken.TokenType.BEARER.equals(current.getToken().getTokenType())
                || !current.getToken().getScopes().equals(Set.of("workbench"))
                || current.getToken().getIssuedAt() == null || current.getToken().getIssuedAt().isAfter(now)
                || current.getToken().getExpiresAt() == null || !current.getToken().getExpiresAt().isAfter(now)) return null;
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(grant.getPrincipalName(), null, java.util.List.of()));
        WorkbenchMembershipService.AccessContext access;
        try {
            access = membership.accessContext();
        } catch (WorkbenchMembershipException exception) {
            if (exception.reason() == WorkbenchMembershipException.Reason.LOGIN_EXPIRED) return null;
            throw exception;
        } finally {
            SecurityContextHolder.getContext().setAuthentication(null);
        }
        if (!boundAccountId.equals(access.userId()) || !access.canAccess() || !access.isDevMember() || access.cancelled()) return null;
        return new WorkbenchCliAuthentication(grant.getPrincipalName(), grant.getId(), Integer.valueOf(access.userId()));
    }
}
