package club.boyuan.official.persistence.repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class WorkbenchMemberRepository {
    public record Account(int id, String name, int status, boolean deleted, long version) {}
    public record Candidate(int id, String name, boolean bound) {}
    public record MemberState(int id, int status, boolean deleted, long version, boolean bound) {}
    public record MemberName(long id, String name) {}

    private final JdbcTemplate jdbc;

    public WorkbenchMemberRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<Candidate> candidates(String role, String pattern, Integer exactId, int limit, long offset) {
        return jdbc.query("""
            SELECT u.user_id, u.name,
              EXISTS (
                SELECT 1 FROM user_role ur
                JOIN role r ON r.role_id = ur.role_id AND r.role_code = ?
                WHERE ur.user_id = u.user_id
              ) AS bound
            FROM `user` u
            WHERE u.is_deleted = 0 AND u.status = 1
              AND (u.name LIKE ? ESCAPE '\\\\' OR (? IS NOT NULL AND u.user_id = ?))
            ORDER BY u.name ASC, u.user_id ASC
            LIMIT ? OFFSET ?
            """,
            (rs, row) -> new Candidate(rs.getInt(1), rs.getString(2), rs.getBoolean(3)),
            role, pattern, exactId, exactId, limit, offset);
    }

    public List<MemberState> snapshots(String role, long after, int limit) {
        return jdbc.query("""
            SELECT u.user_id, u.status, u.is_deleted, u.workbench_membership_version,
              EXISTS (
                SELECT 1 FROM user_role ur
                JOIN role r ON r.role_id = ur.role_id AND r.role_code = ?
                WHERE ur.user_id = u.user_id
              ) AS bound
            FROM `user` u
            WHERE u.user_id > ?
              AND (
                u.workbench_membership_version > 0
                OR EXISTS (
                  SELECT 1 FROM user_role ur
                  JOIN role r ON r.role_id = ur.role_id AND r.role_code = ?
                  WHERE ur.user_id = u.user_id
                )
              )
            ORDER BY u.user_id ASC
            LIMIT ?
            """,
            (rs, row) -> new MemberState(rs.getInt(1), rs.getInt(2), rs.getInt(3) != 0, rs.getLong(4), rs.getBoolean(5)),
            role, after, role, limit);
    }

    public List<MemberName> names(List<Long> ids) {
        String marks = String.join(",", ids.stream().map(id -> "?").toList());
        return jdbc.query(
            "SELECT user_id, name FROM `user` WHERE is_deleted = 0 AND user_id IN (" + marks + ")",
            (rs, row) -> new MemberName(rs.getLong(1), rs.getString(2)),
            ids.stream().map(Long::intValue).toArray());
    }

    public boolean roleEnabled(String role) {
        Integer status = jdbc.query("""
            SELECT status FROM role WHERE role_code = ?
            """, rs -> rs.next() ? rs.getInt(1) : null, role);
        return status != null && status == 1;
    }

    public boolean hasPermission(int userId, String code) {
        Integer count = jdbc.queryForObject("""
            SELECT COUNT(*) FROM user_role ur
            JOIN role r ON r.role_id = ur.role_id AND r.status = 1
            JOIN role_permission rp ON rp.role_id = r.role_id
            JOIN permission p ON p.permission_id = rp.permission_id
            WHERE ur.user_id = ? AND p.permission_code = ?
            """, Integer.class, userId, code);
        return count != null && count > 0;
    }

    public Account byUsername(String username) {
        List<Account> rows = jdbc.query("""
            SELECT user_id, name, status, is_deleted, workbench_membership_version
            FROM `user` WHERE username = ?
            """, this::readAccount, username);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    public Account byId(int userId) {
        List<Account> rows = jdbc.query("""
            SELECT user_id, name, status, is_deleted, workbench_membership_version
            FROM `user` WHERE user_id = ?
            """, this::readAccount, userId);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    private Account readAccount(ResultSet rs, int row) throws SQLException {
        return new Account(rs.getInt(1), rs.getString(2), rs.getInt(3), rs.getInt(4) != 0, rs.getLong(5));
    }
}
