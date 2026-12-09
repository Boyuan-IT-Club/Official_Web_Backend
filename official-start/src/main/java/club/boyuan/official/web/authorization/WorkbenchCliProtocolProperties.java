package club.boyuan.official.web.authorization;

import java.net.URI;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** CLI 协议只使用显式部署地址，避免从不可信 Host 推导签发者与批准页面。 */
@ConfigurationProperties(prefix = "workbench.cli-auth")
public class WorkbenchCliProtocolProperties {
    private String issuer;
    private String verificationUri;
    private Duration accessTokenTimeToLive;
    private Duration refreshTokenTimeToLive;
    private Duration deviceCodeTimeToLive = Duration.ofMinutes(15);

    public String getIssuer() { return issuer; }
    public void setIssuer(String value) { issuer = value; }
    public String getVerificationUri() { return verificationUri; }
    public void setVerificationUri(String value) { verificationUri = value; }
    public Duration getAccessTokenTimeToLive() { return accessTokenTimeToLive; }
    public void setAccessTokenTimeToLive(Duration value) { accessTokenTimeToLive = value; }
    public Duration getRefreshTokenTimeToLive() { return refreshTokenTimeToLive; }
    public void setRefreshTokenTimeToLive(Duration value) { refreshTokenTimeToLive = value; }
    public Duration getDeviceCodeTimeToLive() { return deviceCodeTimeToLive; }
    public void setDeviceCodeTimeToLive(Duration value) { deviceCodeTimeToLive = value; }

    public String getVerificationOrigin() {
        URI uri = validatedUrl(verificationUri);
        return uri.getScheme() + "://" + uri.getRawAuthority();
    }

    /** 开关开启时配置错误立即阻止启动；期限上限只是配置约束，不代表生产承诺。 */
    public void validate() {
        validatedUrl(issuer);
        URI verification = validatedUrl(verificationUri);
        if (!"/cli/authorize".equals(verification.getRawPath())) {
            throw new IllegalArgumentException("verification-uri must point to /cli/authorize");
        }
        validateDuration(accessTokenTimeToLive, Duration.ofDays(1));
        validateDuration(refreshTokenTimeToLive, Duration.ofDays(90));
        validateDuration(deviceCodeTimeToLive, Duration.ofMinutes(30));
    }

    private static URI validatedUrl(String value) {
        if (value == null) throw new IllegalArgumentException("CLI issuer and verification-uri are required");
        URI uri = URI.create(value);
        boolean local = "localhost".equals(uri.getHost()) || "127.0.0.1".equals(uri.getHost())
                || "[::1]".equals(uri.getHost()) || "::1".equals(uri.getHost());
        if (!uri.isAbsolute() || uri.getHost() == null || uri.getUserInfo() != null || uri.getPort() > 65535 || uri.getPort() == 0
                || uri.getQuery() != null || uri.getFragment() != null
                || !("https".equals(uri.getScheme()) || (local && "http".equals(uri.getScheme())))) {
            throw new IllegalArgumentException("CLI URLs require HTTPS or loopback HTTP without query or fragment");
        }
        return uri;
    }

    private static void validateDuration(Duration value, Duration maximum) {
        if (value != null && (value.compareTo(Duration.ofSeconds(1)) < 0 || value.compareTo(maximum) > 0)) {
            throw new IllegalArgumentException("CLI token lifetime is outside the supported range");
        }
    }
}
