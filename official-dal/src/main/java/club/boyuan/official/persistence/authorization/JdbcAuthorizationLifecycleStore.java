package club.boyuan.official.persistence.authorization;

import java.util.List;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** 授权行锁与历史摘要共用同一数据源；调用方必须在事务内先锁授权再改变状态。 */
public final class JdbcAuthorizationLifecycleStore {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;

    public JdbcAuthorizationLifecycleStore(DataSource dataSource) {
        jdbc = new JdbcTemplate(dataSource);
        transaction = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        // MySQL RR 的定位查询可能建立旧快照；锁后框架查询必须读到前一事务提交的轮换。
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    public <T> T inTransaction(Supplier<T> action) {
        return transaction.execute(status -> action.get());
    }

    public boolean lock(String authorizationId) {
        return !jdbc.queryForList("SELECT id FROM oauth2_authorization WHERE id = ? FOR UPDATE",
                String.class, authorizationId).isEmpty();
    }

    public String findHistory(String digest) {
        List<String> ids = jdbc.queryForList(
                "SELECT authorization_id FROM workbench_refresh_history WHERE token_digest = ?",
                String.class, digest);
        return ids.isEmpty() ? null : ids.getFirst();
    }

    public void remember(String digest, String authorizationId) {
        jdbc.update("INSERT INTO workbench_refresh_history (token_digest, authorization_id) VALUES (?, ?)",
                digest, authorizationId);
    }
}
