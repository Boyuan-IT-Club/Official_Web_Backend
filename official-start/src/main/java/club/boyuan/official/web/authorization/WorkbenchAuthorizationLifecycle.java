package club.boyuan.official.web.authorization;

import club.boyuan.official.persistence.authorization.JdbcAuthorizationLifecycleStore;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.Principal;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Set;
import javax.sql.DataSource;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2ErrorCodes;
import org.springframework.security.oauth2.core.OAuth2DeviceCode;
import org.springframework.security.oauth2.core.OAuth2Token;
import org.springframework.security.oauth2.core.OAuth2UserCode;
import org.springframework.security.oauth2.server.authorization.JdbcOAuth2AuthorizationService;
import org.springframework.security.oauth2.server.authorization.OAuth2Authorization;
import org.springframework.security.oauth2.server.authorization.OAuth2TokenType;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2ClientAuthenticationToken;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2DeviceCodeAuthenticationProvider;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2DeviceCodeAuthenticationToken;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2RefreshTokenAuthenticationProvider;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2RefreshTokenAuthenticationToken;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClientRepository;
import org.springframework.security.oauth2.server.authorization.token.OAuth2TokenGenerator;

/** 固定 CLI 的手工装配框架适配器；兑换、刷新和退出必须通过同一授权锁，禁止另接写入 provider。 */
public final class WorkbenchAuthorizationLifecycle {
    private static final Duration APPROVAL_CHALLENGE_LIFETIME = Duration.ofMinutes(15);
    private static final String CHALLENGE_DIGEST = "workbench.approval.digest";
    private static final String CHALLENGE_ACCOUNT = "workbench.approval.account";
    private static final String CHALLENGE_EXPIRY = "workbench.approval.expires_at";
    private static final String POLL_NEXT = "workbench.poll.next_at";
    private static final String POLL_INTERVAL = "workbench.poll.interval";
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();
    private final RegisteredClientRepository clients;
    private final JdbcAuthorizationLifecycleStore lifecycle;
    private final JdbcOAuth2AuthorizationService authorizations;
    private final OAuth2RefreshTokenAuthenticationProvider refreshProvider;
    private final OAuth2DeviceCodeAuthenticationProvider deviceProvider;

    public WorkbenchAuthorizationLifecycle(DataSource dataSource, RegisteredClientRepository clients,
            OAuth2TokenGenerator<? extends OAuth2Token> tokens) {
        this(dataSource, clients, tokens, Clock.systemUTC());
    }

    /** 时钟重载供确定性验证轮询与挑战时限，生产使用 UTC 时钟。 */
    public WorkbenchAuthorizationLifecycle(DataSource dataSource, RegisteredClientRepository clients,
            OAuth2TokenGenerator<? extends OAuth2Token> tokens, Clock clock) {
        this.clock = java.util.Objects.requireNonNull(clock);
        this.clients = clients;
        lifecycle = new JdbcAuthorizationLifecycleStore(dataSource);
        authorizations = new JdbcOAuth2AuthorizationService(
                new org.springframework.jdbc.core.JdbcTemplate(dataSource), clients);
        refreshProvider = new OAuth2RefreshTokenAuthenticationProvider(authorizations, tokens);
        deviceProvider = new OAuth2DeviceCodeAuthenticationProvider(authorizations, tokens);
    }

    /** 框架刷新全调用与历史摘要在独立事务内提交；历史重放使本授权的当前令牌失效。 */
    public Authentication refresh(OAuth2RefreshTokenAuthenticationToken request) {
        var client = requireClient(request.getPrincipal());
        requireScopes(request.getScopes());
        String digest = digest(request.getRefreshToken());
        Outcome result = lifecycle.inTransaction(() -> {
            OAuth2Authorization located = authorizations.findByToken(request.getRefreshToken(), OAuth2TokenType.REFRESH_TOKEN);
            String id = located == null ? lifecycle.findHistory(digest) : located.getId();
            OAuth2Authorization current = lockOwned(id, client);
            if (current == null) return Outcome.rejected();
            requireGrantedScope(current);
            if (lifecycle.findHistory(digest) != null) {
                invalidate(current);
                return Outcome.rejected();
            }
            if (current.getRefreshToken() == null
                    || !request.getRefreshToken().equals(current.getRefreshToken().getToken().getTokenValue())) {
                return Outcome.rejected();
            }
            Authentication refreshed = refreshProvider.authenticate(request);
            lifecycle.remember(digest, id);
            return new Outcome(refreshed, null);
        });
        // 重放失效必须先提交；在事务内抛 OAuth 异常会把失效一起回滚。
        return result.authenticationOrThrow();
    }

    /** 已批准设备授权的兑换也持有授权行锁，避免并发兑换或迟到兑换覆盖退出状态。 */
    public Authentication exchangeDeviceCode(OAuth2DeviceCodeAuthenticationToken request) {
        var client = requireClient(request.getPrincipal());
        Outcome result = lifecycle.inTransaction(() -> {
            OAuth2Authorization located = authorizations.findByToken(request.getDeviceCode(), new OAuth2TokenType("device_code"));
            OAuth2Authorization current = lockOwned(located == null ? null : located.getId(), client);
            if (current == null) return Outcome.rejected();
            return exchangeLocked(current, request);
        });
        return result.authenticationOrThrow();
    }

    /** 生产设备轮询入口；过快请求的递增间隔与下次时间必须先提交再返回 slow_down。 */
    public Authentication pollDeviceCode(OAuth2DeviceCodeAuthenticationToken request) {
        var client = requireClient(request.getPrincipal());
        Outcome result = lifecycle.inTransaction(() -> {
            OAuth2Authorization located = authorizations.findByToken(request.getDeviceCode(), new OAuth2TokenType("device_code"));
            OAuth2Authorization current = lockOwned(located == null ? null : located.getId(), client);
            if (current == null) return Outcome.rejected();
            var device = current.getToken(OAuth2DeviceCode.class);
            if (device == null || device.isInvalidated()) {
                return exchangeLocked(current, request);
            }
            if (!clock.instant().isBefore(device.getToken().getExpiresAt())) {
                invalidate(current);
                return new Outcome(null, new OAuth2AuthenticationException("expired_token"));
            }
            long now = clock.millis();
            Object savedInterval = current.getAttribute(POLL_INTERVAL);
            long interval = savedInterval == null ? 5 : positiveDecimal(savedInterval);
            if (interval % 5 != 0) throw invalidTiming();
            Object next = current.getAttribute(POLL_NEXT);
            long nextAllowed = next == null ? device.getToken().getIssuedAt().toEpochMilli() + 5000 : positiveDecimal(next);
            boolean tooSoon = now < nextAllowed;
            // RFC 8628 要求 slow_down 后本次及后续轮询间隔均增加五秒。
            if (tooSoon) interval = Math.addExact(interval, 5);
            long nextPoll = Math.addExact(now, Math.multiplyExact(interval, 1000));
            // 默认授权 mapper 对多态数值类型有限制；持久化规范十进制字符串而不放宽类型白名单。
            current = OAuth2Authorization.from(current).attribute(POLL_INTERVAL, Long.toString(interval))
                    .attribute(POLL_NEXT, Long.toString(nextPoll)).build();
            authorizations.save(current);
            if (tooSoon) return new Outcome(null, new OAuth2AuthenticationException("slow_down"));
            return exchangeLocked(current, request);
        });
        return result.authenticationOrThrow();
    }

    private Outcome exchangeLocked(OAuth2Authorization current, OAuth2DeviceCodeAuthenticationToken request) {
        if (!current.getAuthorizedScopes().isEmpty()) requireGrantedScope(current);
        Authentication authenticated;
        try {
            authenticated = deviceProvider.authenticate(request);
        } catch (OAuth2AuthenticationException exception) {
            if (OAuth2ErrorCodes.SERVER_ERROR.equals(exception.getError().getErrorCode())) throw exception;
            return new Outcome(null, exception);
        }
        requireGrantedScope(authorizations.findById(current.getId()));
        return new Outcome(authenticated, null);
    }

    /** 生成只绑定当前账号的短期挑战；刷新页面会替换挑战，绝不批准设备。 */
    public ApprovalChallenge approvalContext(String userCode, String accountId) {
        requireAccount(accountId);
        return lifecycle.inTransaction(() -> {
            OAuth2Authorization current = lockPending(userCode);
            byte[] bytes = new byte[32];
            random.nextBytes(bytes);
            String challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
            Instant expiry = clock.instant().plus(APPROVAL_CHALLENGE_LIFETIME);
            Instant userExpiry = current.getToken(OAuth2UserCode.class).getToken().getExpiresAt();
            Instant deviceExpiry = current.getToken(OAuth2DeviceCode.class).getToken().getExpiresAt();
            if (expiry.isAfter(userExpiry)) expiry = userExpiry;
            if (expiry.isAfter(deviceExpiry)) expiry = deviceExpiry;
            authorizations.save(OAuth2Authorization.from(current)
                    .attribute(CHALLENGE_DIGEST, digest(challenge)).attribute(CHALLENGE_ACCOUNT, accountId)
                    .attribute(CHALLENGE_EXPIRY, Long.toString(expiry.toEpochMilli())).build());
            return new ApprovalChallenge(userCode,
                    clients.findById(current.getRegisteredClientId()).getClientName(), expiry, challenge);
        });
    }

    /** 一次性消费挑战后批准或拒绝；调用方必须已核对网页账号与实时准入。 */
    public void decide(String userCode, String challenge, String accountId, Authentication browser, boolean approve) {
        requireAccount(accountId);
        if (browser == null || !browser.isAuthenticated() || browser.getName() == null || browser.getName().isBlank()) {
            throw new WorkbenchCliAuthorizationException(401, "网页登录已失效");
        }
        lifecycle.inTransaction(() -> {
            OAuth2Authorization current = lockPending(userCode);
            String expected = current.getAttribute(CHALLENGE_DIGEST);
            Object expiry = current.getAttribute(CHALLENGE_EXPIRY);
            if (challenge == null || challenge.length() > 128 || expected == null || expiry == null
                    || clock.millis() >= positiveDecimal(expiry) || !accountId.equals(current.getAttribute(CHALLENGE_ACCOUNT))
                    || !MessageDigest.isEqual(expected.getBytes(StandardCharsets.US_ASCII),
                            digest(challenge).getBytes(StandardCharsets.US_ASCII))) throw invalidApproval();
            var builder = OAuth2Authorization.from(current).attributes(attributes -> {
                attributes.remove(CHALLENGE_DIGEST);
                attributes.remove(CHALLENGE_ACCOUNT);
                attributes.remove(CHALLENGE_EXPIRY);
            }).invalidate(current.getToken(OAuth2UserCode.class).getToken());
            if (approve) {
                builder.principalName(browser.getName()).authorizedScopes(Set.of("workbench"))
                        .attribute(Principal.class.getName(), UsernamePasswordAuthenticationToken.authenticated(
                                browser.getName(), null, java.util.List.of()))
                        .attribute("workbench.account_id", accountId);
            } else {
                builder.invalidate(current.getToken(OAuth2DeviceCode.class).getToken());
            }
            authorizations.save(builder.build());
            return null;
        });
    }

    private OAuth2Authorization lockPending(String userCode) {
        if (userCode == null || userCode.isBlank() || userCode.length() > 128) throw invalidApproval();
        OAuth2Authorization located = authorizations.findByToken(userCode, new OAuth2TokenType("user_code"));
        if (located == null || !lifecycle.lock(located.getId())) throw invalidApproval();
        OAuth2Authorization current = authorizations.findById(located.getId());
        if (current == null) throw invalidApproval();
        var client = clients.findById(current.getRegisteredClientId());
        if (client == null) throw invalidApproval();
        requireClient(new OAuth2ClientAuthenticationToken(client, ClientAuthenticationMethod.NONE, null));
        var user = current.getToken(OAuth2UserCode.class);
        var device = current.getToken(OAuth2DeviceCode.class);
        Instant now = clock.instant();
        if (!AuthorizationGrantType.DEVICE_CODE.equals(current.getAuthorizationGrantType())
                || user == null || device == null || user.isInvalidated() || device.isInvalidated()
                || !userCode.equals(user.getToken().getTokenValue())
                || !now.isBefore(user.getToken().getExpiresAt()) || !now.isBefore(device.getToken().getExpiresAt())
                || current.getAccessToken() != null || current.getRefreshToken() != null
                || !current.getAuthorizedScopes().isEmpty()) throw invalidApproval();
        return current;
    }

    private static void requireAccount(String accountId) {
        if (accountId == null || !accountId.matches("[1-9][0-9]{0,9}")) throw invalidApproval();
    }

    private static long positiveDecimal(Object value) {
        if (!(value instanceof String decimal) || !decimal.matches("[1-9][0-9]{0,18}")) throw invalidTiming();
        try {
            return Long.parseLong(decimal);
        } catch (NumberFormatException exception) {
            throw invalidTiming();
        }
    }

    private static IllegalStateException invalidTiming() {
        return new IllegalStateException("Invalid persisted authorization timing");
    }

    private static WorkbenchCliAuthorizationException invalidApproval() {
        return new WorkbenchCliAuthorizationException(400, "授权请求或确认材料无效");
    }

    /** 页面展示所需的授权信息；challenge 仅在生成时返回明文。 */
    public record ApprovalChallenge(String userCode, String clientName, Instant expiresAt, String challenge) {}

    /** 当前 access、refresh 或已消费 refresh 均仅撤销所属授权；未知令牌静默成功。 */
    public void revoke(String token, OAuth2ClientAuthenticationToken client) {
        requireClient(client);
        lifecycle.inTransaction(() -> {
            OAuth2Authorization located = authorizations.findByToken(token, OAuth2TokenType.ACCESS_TOKEN);
            if (located == null) located = authorizations.findByToken(token, OAuth2TokenType.REFRESH_TOKEN);
            String id = located == null ? lifecycle.findHistory(digest(token)) : located.getId();
            OAuth2Authorization current = lockOwned(id, client);
            if (current != null) invalidate(current);
            return null;
        });
    }

    private OAuth2Authorization lockOwned(String id, OAuth2ClientAuthenticationToken client) {
        if (id == null || !lifecycle.lock(id)) return null;
        OAuth2Authorization current = authorizations.findById(id);
        if (current == null) return null;
        if (!current.getRegisteredClientId().equals(client.getRegisteredClient().getId())) {
            throw new OAuth2AuthenticationException(OAuth2ErrorCodes.INVALID_CLIENT);
        }
        return current;
    }

    private static void requireGrantedScope(OAuth2Authorization current) {
        if (!current.getAuthorizedScopes().equals(Set.of("workbench"))) throw invalidGrant();
    }

    private void invalidate(OAuth2Authorization current) {
        var builder = OAuth2Authorization.from(current);
        if (current.getAccessToken() != null) builder.invalidate(current.getAccessToken().getToken());
        if (current.getRefreshToken() != null) builder.invalidate(current.getRefreshToken().getToken());
        if (current.getToken(org.springframework.security.oauth2.core.OAuth2DeviceCode.class) != null) builder.invalidate(current.getToken(org.springframework.security.oauth2.core.OAuth2DeviceCode.class).getToken());
        if (current.getToken(org.springframework.security.oauth2.core.OAuth2UserCode.class) != null) builder.invalidate(current.getToken(org.springframework.security.oauth2.core.OAuth2UserCode.class).getToken());
        authorizations.save(builder.build());
    }

    private static OAuth2ClientAuthenticationToken requireClient(Object principal) {
        if (!(principal instanceof OAuth2ClientAuthenticationToken client) || !client.isAuthenticated()
                || client.getRegisteredClient() == null
                || !"workbench-cli".equals(client.getRegisteredClient().getClientId())
                || !ClientAuthenticationMethod.NONE.equals(client.getClientAuthenticationMethod())
                || !client.getRegisteredClient().getClientAuthenticationMethods().equals(Set.of(ClientAuthenticationMethod.NONE))
                || !client.getRegisteredClient().getAuthorizationGrantTypes().equals(
                        Set.of(AuthorizationGrantType.DEVICE_CODE, AuthorizationGrantType.REFRESH_TOKEN))
                || !client.getRegisteredClient().getScopes().equals(Set.of("workbench"))
                || !org.springframework.security.oauth2.server.authorization.settings.OAuth2TokenFormat.REFERENCE.equals(
                        client.getRegisteredClient().getTokenSettings().getAccessTokenFormat())
                || client.getRegisteredClient().getTokenSettings().isReuseRefreshTokens()) {
            throw new OAuth2AuthenticationException(OAuth2ErrorCodes.INVALID_CLIENT);
        }
        return client;
    }

    private static void requireScopes(Set<String> scopes) {
        if (!scopes.isEmpty() && !scopes.equals(Set.of("workbench"))) {
            throw new OAuth2AuthenticationException(OAuth2ErrorCodes.INVALID_SCOPE);
        }
    }

    private static String digest(String token) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is required by the Java runtime", exception);
        }
    }

    private static OAuth2AuthenticationException invalidGrant() {
        return new OAuth2AuthenticationException(OAuth2ErrorCodes.INVALID_GRANT);
    }

    private record Outcome(Authentication authentication, OAuth2AuthenticationException error) {
        static Outcome rejected() { return new Outcome(null, invalidGrant()); }
        Authentication authenticationOrThrow() {
            if (error != null) throw error;
            return authentication;
        }
    }
}
