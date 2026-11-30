package club.boyuan.official.domain.organization.service;

import club.boyuan.official.domain.organization.error.WorkbenchMembershipException.Reason;

import club.boyuan.official.domain.organization.error.WorkbenchMembershipException;
import club.boyuan.official.domain.organization.model.DevRole;
import club.boyuan.official.domain.organization.query.CandidateSearch;

import club.boyuan.official.common.utils.SecurityUtil;
import com.fasterxml.jackson.annotation.JsonProperty;
import club.boyuan.official.domain.organization.service.UserRoleService;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import club.boyuan.official.persistence.repository.WorkbenchMemberRepository;
import club.boyuan.official.persistence.repository.WorkbenchMemberRepository.Account;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** 按数据库里的账号、角色绑定和有效权限计算工作台准入，并只增删研发组这一条绑定。 */
@Service
public class WorkbenchMembershipService {
    private static final Logger logger = LoggerFactory.getLogger(WorkbenchMembershipService.class);

    public record AccessContext(
        String userId,
        String name,
        @JsonProperty("isDevMember") boolean isDevMember,
        boolean canAccess,
        boolean canManageMembers,
        String membershipVersion,
        boolean cancelled
    ) {}

    public record DevMemberState(String userId, boolean bound, String membershipVersion, boolean cancelled) {}

    public record Candidate(String id, String name, boolean isMember) {}

    public record CandidatePage(List<Candidate> items, boolean hasMore) {}

    public record Snapshot(
        String userId,
        boolean bound,
        boolean cancelled,
        boolean accountEnabled,
        String membershipVersion
    ) {}

    public record SnapshotPage(List<Snapshot> items, String nextCursor) {}

    public record Name(long id, String name) {}

    private final WorkbenchMemberRepository members;
    private final DevMembershipLedger ledger;
    private final UserRoleService roles;

    public WorkbenchMembershipService(WorkbenchMemberRepository members, DevMembershipLedger ledger, UserRoleService roles) {
        this.members = members;
        this.ledger = ledger;
        this.roles = roles;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public AccessContext accessContext() {
        Account account = operator();
        return contextOf(account);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public CandidatePage candidates(String raw, int page, int size) {
        requireManager();
        CandidateSearch.Query query = CandidateSearch.parse(raw, page, size);
        if (query.blank()) return new CandidatePage(List.of(), false);
        long offset = (query.page() - 1L) * query.size();
        List<Candidate> rows = members.candidates(DevRole.CODE, CandidateSearch.like(query.text()),
                query.exactId(), query.size() + 1, offset).stream()
            .map(row -> new Candidate(Integer.toString(row.id()), row.name(), row.bound()))
            .toList();
        boolean hasMore = rows.size() > query.size();
        if (hasMore) rows = new ArrayList<>(rows.subList(0, query.size()));
        return new CandidatePage(rows, hasMore);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
    public DevMemberState add(int userId) {
        Account operator = lockForChange(userId);
        Account target = requirePresent(userId);
        if (target.deleted()) throw missing();
        if (target.status() != 1) throw new WorkbenchMembershipException(Reason.ACCOUNT_DISABLED, "账号已停用");
        Integer roleId = requireRole();
        if (!ledger.bound(target.id())) roles.addRoleToUser(target.id(), roleId);
        DevMemberState state = stateOf(target.id());
        logger.info(
            "工作台添加研发组成员 operator={} target={} role={} bound={} version={}",
            operator.id(), state.userId(), DevRole.CODE, state.bound(), state.membershipVersion());
        return state;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
    public DevMemberState remove(int userId) {
        Account operator = lockForChange(userId);
        Account target = requirePresent(userId);
        if (target.deleted()) {
            ledger.exitIfBound(target.id());
        } else if (ledger.bound(target.id())) {
            Integer roleId = requireRole();
            roles.removeRoleFromUser(target.id(), roleId);
        }
        DevMemberState state = stateOf(target.id());
        logger.info(
            "工作台移出研发组成员 operator={} target={} role={} bound={} version={}",
            operator.id(), state.userId(), DevRole.CODE, state.bound(), state.membershipVersion());
        return state;
    }

    public SnapshotPage reconcile(String cursor, int limit) {
        long after = parseCursor(cursor);
        int size = limit < 1 ? 200 : Math.min(limit, 500);
        List<Snapshot> rows = members.snapshots(DevRole.CODE, after, size + 1).stream()
            .map(row -> snapshot(row.id(), row.status(), row.deleted(), row.version(), row.bound()))
            .toList();
        String next = null;
        if (rows.size() > size) {
            rows = new ArrayList<>(rows.subList(0, size));
            next = rows.get(rows.size() - 1).userId();
        }
        return new SnapshotPage(rows, next);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Snapshot one(int userId) {
        Account account = members.byId(userId);
        if (account == null) {
            return new Snapshot(Integer.toString(userId), false, true, false, "0");
        }
        return snapshot(account.id(), account.status(), account.deleted(), account.version(), ledger.bound(account.id()));
    }

    public List<Name> names(List<Long> ids) {
        if (ids == null || ids.isEmpty() || ids.size() > 100 || ids.stream().anyMatch(id -> id == null || id <= 0 || id > Integer.MAX_VALUE)) {
            throw new WorkbenchMembershipException(Reason.INVALID_INPUT, "每次可查询 1 至 100 个成员");
        }
        return members.names(ids).stream().map(row -> new Name(row.id(), row.name())).toList();
    }

    private Snapshot snapshot(int id, int status, boolean deleted, long version, boolean bound) {
        boolean cancelled = deleted;
        return new Snapshot(
            Integer.toString(id),
            bound && !cancelled,
            cancelled,
            status == 1 && !cancelled,
            Long.toString(version));
    }

    private DevMemberState stateOf(int userId) {
        Account account = requirePresent(userId);
        boolean bound = !account.deleted() && ledger.bound(userId);
        return new DevMemberState(Integer.toString(userId), bound, Long.toString(account.version()), account.deleted());
    }

    private AccessContext contextOf(Account account) {
        boolean bound = !account.deleted() && ledger.bound(account.id());
        boolean roleEnabled = members.roleEnabled(DevRole.CODE);
        boolean access = !account.deleted() && account.status() == 1 && bound && roleEnabled && members.hasPermission(account.id(), DevRole.ACCESS);
        boolean manage = access && members.hasPermission(account.id(), DevRole.MANAGE);
        return new AccessContext(
            Integer.toString(account.id()),
            account.name(),
            bound,
            access,
            manage,
            Long.toString(account.version()),
            account.deleted());
    }

    private Account lockForChange(int targetId) {
        int operatorId = operator().id();
        ledger.lock(Math.min(operatorId, targetId));
        if (operatorId != targetId) ledger.lock(Math.max(operatorId, targetId));
        return requireManager();
    }

    private Account requireManager() {
        Account account = operator();
        if (!contextOf(account).canManageMembers()) {
            throw new WorkbenchMembershipException(Reason.MANAGER_REQUIRED, "没有成员管理权限");
        }
        return account;
    }

    private Account operator() {
        Account account = members.byUsername(SecurityUtil.getCurrentUsername());
        if (account == null) throw new WorkbenchMembershipException(Reason.LOGIN_EXPIRED, "登录已失效");
        return account;
    }

    private Account requirePresent(int userId) {
        Account account = members.byId(userId);
        if (account == null) throw missing();
        return account;
    }

    private Integer requireRole() {
        Integer roleId = ledger.devRoleId();
        if (roleId == null) {
            throw new WorkbenchMembershipException(Reason.ROLE_UNAVAILABLE, "研发组角色尚未初始化");
        }
        return roleId;
    }

    private static WorkbenchMembershipException missing() {
        return new WorkbenchMembershipException(Reason.ACCOUNT_MISSING, "目标账号不存在");
    }

    private static long parseCursor(String cursor) {
        if (cursor == null || cursor.isBlank()) return 0;
        try {
            long value = Long.parseLong(cursor);
            if (value < 0) throw new NumberFormatException();
            return value;
        } catch (NumberFormatException e) {
            throw new WorkbenchMembershipException(Reason.INVALID_INPUT, "游标无效");
        }
    }
}
