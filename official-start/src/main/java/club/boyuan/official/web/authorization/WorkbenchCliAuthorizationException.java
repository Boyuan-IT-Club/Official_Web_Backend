package club.boyuan.official.web.authorization;

/** 浏览器授权的预期拒绝；状态码不携带令牌或内部授权细节。 */
public final class WorkbenchCliAuthorizationException extends RuntimeException {
    private final int status;
    public WorkbenchCliAuthorizationException(int status, String message) {
        super(message);
        this.status = status;
    }
    public int status() { return status; }
}
