package club.boyuan.official.web.security;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.Locale;
import java.util.Optional;

/**
 * 统一登录 SSO 会话服务：在 Redis 维护服务端会话，通过 HttpOnly Cookie 跨子域共享。
 */
@Service
public class SsoSessionService {

    public static final String SESSION_KEY_PREFIX = "sso:session:";

    private final SsoAuthProperties properties;
    private final StringRedisTemplate stringRedisTemplate;
    private final SecureRandom secureRandom = new SecureRandom();

    public SsoSessionService(SsoAuthProperties properties, StringRedisTemplate stringRedisTemplate) {
        this.properties = properties;
        this.stringRedisTemplate = stringRedisTemplate;
    }

    public String createSession(Integer userId) {
        byte[] bytes = new byte[32];
        secureRandom.nextBytes(bytes);
        String sid = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        long ttlMs = Math.max(60_000L, properties.getSessionTtlMs());
        stringRedisTemplate.opsForValue().set(SESSION_KEY_PREFIX + sid, String.valueOf(userId), Duration.ofMillis(ttlMs));
        return sid;
    }

    public Optional<Integer> findUserId(String sid) {
        if (sid == null || sid.isBlank()) {
            return Optional.empty();
        }
        String raw = stringRedisTemplate.opsForValue().get(SESSION_KEY_PREFIX + sid);
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        try {
            return Optional.of(Integer.parseInt(raw.trim()));
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
    }

    public boolean isSessionActive(String sid) {
        if (sid == null || sid.isBlank()) {
            return false;
        }
        return Boolean.TRUE.equals(stringRedisTemplate.hasKey(SESSION_KEY_PREFIX + sid));
    }

    public void revokeSession(String sid) {
        if (sid != null && !sid.isBlank()) {
            stringRedisTemplate.delete(SESSION_KEY_PREFIX + sid);
        }
    }

    public Optional<String> extractSessionId(HttpServletRequest request) {
        if (request == null || request.getCookies() == null) {
            return Optional.empty();
        }
        String cookieName = properties.getCookieName();
        for (Cookie cookie : request.getCookies()) {
            if (cookieName.equals(cookie.getName()) && cookie.getValue() != null && !cookie.getValue().isBlank()) {
                return Optional.of(cookie.getValue().trim());
            }
        }
        return Optional.empty();
    }

    public ResponseCookie buildSessionCookie(String sid) {
        long maxAgeSeconds = Math.max(60L, properties.getSessionTtlMs() / 1000L);
        return baseCookieBuilder(sid).maxAge(Duration.ofSeconds(maxAgeSeconds)).build();
    }

    public ResponseCookie buildClearCookie() {
        return baseCookieBuilder("").maxAge(Duration.ZERO).build();
    }

    private ResponseCookie.ResponseCookieBuilder baseCookieBuilder(String value) {
        ResponseCookie.ResponseCookieBuilder builder = ResponseCookie.from(properties.getCookieName(), value)
                .httpOnly(true)
                .secure(properties.isCookieSecure())
                .sameSite(properties.getCookieSameSite())
                .path(properties.getCookiePath());
        String domain = properties.getCookieDomain();
        if (domain != null && !domain.isBlank()) {
            builder.domain(domain.trim());
        }
        return builder;
    }

    public boolean isTrustedOrigin(String origin) {
        if (origin == null || origin.isBlank()) {
            return false;
        }
        String normalized = normalizeOrigin(origin);
        if (normalized == null) {
            return false;
        }
        for (String allowed : properties.getTrustedOrigins()) {
            if (allowed == null || allowed.isBlank()) {
                continue;
            }
            String pattern = allowed.trim().toLowerCase(Locale.ROOT);
            if (pattern.endsWith(":*")) {
                String prefix = pattern.substring(0, pattern.length() - 1); // keep trailing ':'
                if (normalized.startsWith(prefix)) {
                    String portPart = normalized.substring(prefix.length());
                    if (portPart.matches("\\d{1,5}")) {
                        return true;
                    }
                }
            } else if (normalized.equals(pattern)) {
                return true;
            }
        }
        return false;
    }

    private String normalizeOrigin(String raw) {
        try {
            URI uri = URI.create(raw.trim());
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (scheme == null || host == null) {
                return null;
            }
            if (uri.getRawUserInfo() != null) {
                return null;
            }
            String lowerScheme = scheme.toLowerCase(Locale.ROOT);
            if (!"https".equals(lowerScheme) && !"http".equals(lowerScheme)) {
                return null;
            }
            String lowerHost = host.toLowerCase(Locale.ROOT);
            int port = uri.getPort();
            boolean defaultPort = (port == -1)
                    || ("http".equals(lowerScheme) && port == 80)
                    || ("https".equals(lowerScheme) && port == 443);
            return defaultPort ? (lowerScheme + "://" + lowerHost) : (lowerScheme + "://" + lowerHost + ":" + port);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
