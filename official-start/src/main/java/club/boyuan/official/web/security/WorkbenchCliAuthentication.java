package club.boyuan.official.web.security;

import java.util.List;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

/** 已通过当前工作台资格校验的 CLI 身份；授权标识独立于真实用户名。 */
public final class WorkbenchCliAuthentication extends AbstractAuthenticationToken {
    /** 批准时由服务端当前身份写入的不可变账号 ID，不能使用可变用户名替代。 */
    public static final String ACCOUNT_ID_ATTRIBUTE = "workbench.account_id";
    private final String username;
    private final String grantId;

    public WorkbenchCliAuthentication(String username, String grantId, Integer userId) {
        super(List.of(new SimpleGrantedAuthority("workbench:access")));
        this.username = username;
        this.grantId = grantId;
        setDetails(userId);
        super.setAuthenticated(true);
    }

    public String getGrantId() { return grantId; }
    @Override public Object getPrincipal() { return username; }
    @Override public Object getCredentials() { return null; }
}
