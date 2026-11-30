package club.boyuan.official.domain.organization.error;

public final class WorkbenchMembershipException extends RuntimeException {
    public enum Reason { INVALID_INPUT, LOGIN_EXPIRED, MANAGER_REQUIRED, ACCOUNT_MISSING, ACCOUNT_DISABLED, ROLE_UNAVAILABLE }

    private final Reason reason;

    public WorkbenchMembershipException(Reason reason, String message) {
        super(message);
        this.reason = reason;
    }

    public Reason reason() {
        return reason;
    }
}
