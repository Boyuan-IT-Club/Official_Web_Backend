package club.boyuan.official.common.utils;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.SignatureAlgorithm;
import io.jsonwebtoken.security.Keys;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Component;

import java.security.Key;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

@Component
public class JwtTokenUtil {

    @Value("${jwt.expiration}")
    private long expirationTime;

    @Value("${jwt.secret}")
    private String secretKey;

   private final RedisTemplate<String, Object> redisTemplate;

   public JwtTokenUtil(RedisTemplate<String, Object> redisTemplate) {
       this.redisTemplate = redisTemplate;
   }

    private Key getSigningKey() {
        return Keys.hmacShaKeyFor(secretKey.getBytes());
    }
    // 从令牌中提取用户名
    public String extractUsername(String token) {
        return extractClaim(token, Claims::getSubject);
    }

    // 从令牌中提取用户ID
    public Integer extractUserId(String token) {
        return extractClaim(token, claims -> claims.get("userId", Integer.class));
    }

    // 从令牌中提取角色
    public List<String> extractRoles(String token) {
        return extractClaim(token, claims -> claims.get("roles", List.class));
    }

    // 从令牌中提取角色名
    public List<String> extractRoleNames(String token) {
        return extractClaim(token, claims -> claims.get("roleNames", List.class));
    }

    // 从令牌中提取权限
    public List<String> extractPermissions(String token) {
        return extractClaim(token, claims -> claims.get("permissions", List.class));
    }

    // 从令牌中提取权限码
    public List<String> extractPermissionCodes(String token) {
        return extractClaim(token, claims -> claims.get("permissionCodes", List.class));
    }

    // 从令牌中提取过期时间
    public Date extractExpiration(String token) {
        return extractClaim(token, Claims::getExpiration);
    }

    // 从令牌中提取声明
    public <T> T extractClaim(String token, Function<Claims, T> claimsResolver) {
        final Claims claims = extractAllClaims(token);
        return claimsResolver.apply(claims);
    }

    // 从令牌中提取所有声明
    private Claims extractAllClaims(String token) {
        return Jwts.parserBuilder()
                .setSigningKey(getSigningKey())
                .build()
                .parseClaimsJws(token)
                .getBody();
    }

    // 检查令牌是否过期
    private Boolean isTokenExpired(String token) {
        return extractExpiration(token).before(new Date());
    }

    // 生成令牌
    public String generateToken(String username) {
        return generateToken(username, null, null, null);
    }

    public String generateToken(String username, Integer userId, List<String> roles) {
        return generateToken(username, userId, roles, null);
    }

    public String generateToken(String username, Integer userId, List<String> roleNames, List<String> permissionCodes) {
        return generateToken(username, userId, roleNames, permissionCodes, null);
    }

    public String generateToken(String username, Integer userId, List<String> roleNames,
                                List<String> permissionCodes, String sessionId) {
        Map<String, Object> claims = new HashMap<>();
        claims.put("userId", userId);
        claims.put("roleNames", roleNames);
        claims.put("permissionCodes", permissionCodes);
        if (sessionId != null && !sessionId.isBlank()) {
            claims.put("sid", sessionId);
        }
        return createToken(claims, username);
    }

    // 从令牌中提取 SSO 会话 ID（非 SSO 签发的旧令牌返回 null）
    public String extractSessionId(String token) {
        return extractClaim(token, claims -> claims.get("sid", String.class));
    }

    // 创建令牌
    private String createToken(Map<String, Object> claims, String subject) {
        return Jwts.builder()
                .setClaims(claims)
                .setSubject(subject)
                .setIssuedAt(new Date(System.currentTimeMillis()))
                .setExpiration(new Date(System.currentTimeMillis() + expirationTime))
                .signWith(getSigningKey(), SignatureAlgorithm.HS256)
                .compact();
    }

    // 验证令牌
    public Boolean validateToken(String token, String username) {
        try {
            final String extractedUsername = extractUsername(token);
            return (extractedUsername.equals(username) && !isTokenExpired(token) && !isTokenRevoked(token));
        } catch (JwtException | IllegalArgumentException e) {
            // 令牌格式非法、签名不匹配或已过期等情况一律视为验证不通过
            return false;
        }
    }

    public static final String BLACKLIST_KEY_PREFIX = "jwt:blacklist:";

    // 吊销令牌
    public void revokeToken(String token) {
        long timeToLive = extractExpiration(token).getTime() - System.currentTimeMillis();
        if (timeToLive > 0) {
            redisTemplate.opsForValue().set(BLACKLIST_KEY_PREFIX + token, "revoked", timeToLive, TimeUnit.MILLISECONDS);
        }
    }

    // 检查令牌是否已吊销
    public boolean isTokenRevoked(String token) {
        return Boolean.TRUE.equals(redisTemplate.hasKey(BLACKLIST_KEY_PREFIX + token));
    }
}