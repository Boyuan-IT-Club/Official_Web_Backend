package club.boyuan.official.web.authorization;

import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.security.oauth2.server.authorization.token.OAuth2AccessTokenGenerator;
import org.springframework.security.oauth2.server.authorization.token.OAuth2TokenContext;
import org.springframework.security.oauth2.server.authorization.token.OAuth2TokenGenerator;

/** 复用框架 reference access 的随机值及有效期，仅添加凭据类型前缀；不生成 refresh。 */
public final class WorkbenchCliAccessTokenGenerator implements OAuth2TokenGenerator<OAuth2AccessToken> {
    public static final String PREFIX = "wbcli_";
    private final OAuth2AccessTokenGenerator delegate = new OAuth2AccessTokenGenerator();

    @Override
    public OAuth2AccessToken generate(OAuth2TokenContext context) {
        OAuth2AccessToken generated = delegate.generate(context);
        if (generated == null) return null;
        return new OAuth2AccessToken(generated.getTokenType(), PREFIX + generated.getTokenValue(),
                generated.getIssuedAt(), generated.getExpiresAt(), generated.getScopes());
    }
}
