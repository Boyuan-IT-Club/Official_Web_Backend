package club.boyuan.official.web.authorization;

import club.boyuan.official.OfficialApplication;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import org.slf4j.LoggerFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;

/** 在独立本地数据库上启动完整官网，并创建可重复使用的真实账号夹具。 */
public final class WorkbenchCliLiveLauncher {
    private WorkbenchCliLiveLauncher() {}

    /** 参数只接受私有运行配置路径，凭据不会进入命令行或日志。 */
    public static void main(String[] args) throws Exception {
        JsonNode runtime = new ObjectMapper().readTree(Path.of(args[0]).toFile());
        Map<String, Object> properties = new HashMap<>();
        properties.put("spring.config.import", "");
        properties.put("server.address", "127.0.0.1");
        properties.put("server.port", runtime.path("officialPort").asInt(18080));
        properties.put("spring.datasource.url", runtime.required("officialDbUrl").asText());
        properties.put("spring.datasource.username", runtime.required("mysqlUsername").asText());
        properties.put("spring.datasource.password", runtime.required("mysqlPassword").asText());
        properties.put("spring.data.redis.host", "127.0.0.1");
        properties.put("spring.data.redis.port", runtime.required("redisPort").asInt());
        properties.put("spring.data.redis.password", runtime.path("redisPassword").asText(""));
        properties.put("jwt.secret", runtime.required("jwtSecret").asText());
        properties.put("workbench.directory-token", runtime.required("directoryToken").asText());
        properties.put("workbench.cli-auth.enabled", true);
        properties.put("workbench.cli-auth.issuer", "http://127.0.0.1:" + runtime.path("officialPort").asInt(18080));
        properties.put("workbench.cli-auth.verification-uri", "http://127.0.0.1:" + runtime.path("frontendPort").asInt(18179) + "/cli/authorize");
        properties.put("workbench.cli-auth.access-token-time-to-live", runtime.path("accessTtlSeconds").asInt(60) + "s");
        properties.put("workbench.cli-auth.refresh-token-time-to-live", "1h");
        properties.put("workbench.cli-auth.device-code-time-to-live", "10m");
        properties.put("spring.rabbitmq.listener.simple.auto-startup", false);
        properties.put("spring.rabbitmq.listener.direct.auto-startup", false);
        properties.put("outbox.enabled", false);
        properties.put("interview.notification.enabled", false);
        properties.put("interview.notification.eve-reminder-cron", "-");
        properties.put("interview.notification.day-reminder-cron", "-");
        properties.put("spring.mail.host", "127.0.0.1");
        properties.put("spring.mail.port", 9);
        properties.put("spring.mail.username", "local-live@example.invalid");
        properties.put("spring.mail.password", "");
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("localLiveRuntime", properties));
        SpringApplication application = new SpringApplication(OfficialApplication.class);
        application.setEnvironment(environment);
        var context = application.run();
        JdbcTemplate jdbc = context.getBean(JdbcTemplate.class);
        PasswordEncoder encoder = context.getBean(PasswordEncoder.class);
        for (JsonNode account : runtime.required("accounts")) {
            jdbc.update("INSERT INTO `user` (username,password,email,name,status,is_deleted) VALUES (?,?,?,?,1,0) "
                            + "ON DUPLICATE KEY UPDATE password=VALUES(password),name=VALUES(name),status=1,is_deleted=0",
                    account.required("username").asText(), encoder.encode(account.required("password").asText()),
                    account.required("email").asText(), account.required("name").asText());
            jdbc.update("INSERT IGNORE INTO user_role(user_id,role_id) SELECT u.user_id,r.role_id FROM `user` u "
                            + "JOIN role r ON r.role_code='website_dev_member' WHERE u.username=?",
                    account.required("username").asText());
        }
        LoggerFactory.getLogger(WorkbenchCliLiveLauncher.class).info("Live website ready; real database account fixtures initialized");
    }
}
