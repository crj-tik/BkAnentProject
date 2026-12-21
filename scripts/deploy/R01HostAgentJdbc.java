import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.*;
import java.util.UUID;

/** 在 Windows 宿主用 Agent 仓库默认的 Connector/J 参数；不接受外部 URL、账号或降级开关。 */
class R01HostAgentJdbc {
    static final String URL = "jdbc:mysql://127.0.0.1:3306/bk_agent?useUnicode=true&characterEncoding=UTF-8&serverTimezone=Asia/Shanghai";
    static final String USER = "agent_host_jvm";

    static void require(boolean ok) {
        if (!ok) throw new IllegalStateException("Unexpected r01 JDBC verification result");
    }

    static String scalar(Statement s, String sql) throws SQLException {
        try (var rs = s.executeQuery(sql)) {
            require(rs.next());
            return rs.getString(1);
        }
    }

    static void denied(Statement s, String sql, int expected) throws SQLException {
        try { s.execute(sql); } catch (SQLException e) {
            if (e.getErrorCode() == expected && e.getSQLState().equals("42000")) return;
            throw e;
        }
        throw new IllegalStateException("Expected MySQL to deny: " + sql);
    }

    public static void main(String[] args) throws Exception {
        require(args.length == 2 && System.getProperty("os.name").startsWith("Windows"));
        var lines = Files.readAllLines(Path.of(args[0]));
        require(lines.size() == 2 && lines.get(0).equals("DEV_APP_MYSQL_USER=" + USER)
                && lines.get(1).matches("DEV_APP_MYSQL_PASSWORD=[0-9a-f]{64}"));
        try (var c = DriverManager.getConnection(URL, USER, lines.get(1).substring(lines.get(1).indexOf('=') + 1));
             var s = c.createStatement()) {
            require(scalar(s, "SELECT @@server_uuid").equals(args[1]));
            require(scalar(s, "SELECT CURRENT_USER()").equals(USER + "@172.24.0.1"));
            require(scalar(s, "SELECT DATABASE()").equals("bk_agent"));
            try (var rs = s.executeQuery("SHOW SESSION STATUS LIKE 'Ssl_cipher'")) {
                require(rs.next() && !rs.getString(2).isBlank());
            }
            // 只在已确认支持回滚的现有表放入唯一测试行；无论哪一步出错都回滚。
            require(scalar(s, "SELECT ENGINE FROM information_schema.TABLES WHERE TABLE_SCHEMA='bk_agent' AND TABLE_NAME='agent_memory_cursor'").equals("InnoDB"));
            String key = UUID.randomUUID().toString().replace("-", "");
            c.setAutoCommit(false);
            try {
                require(s.executeUpdate("INSERT INTO agent_memory_cursor(context_id,writer_fence,last_sequence) VALUES ('" + key + "',1,0)") == 1);
                require(s.executeUpdate("UPDATE agent_memory_cursor SET last_sequence=1 WHERE context_id='" + key + "'") == 1);
                require(scalar(s, "SELECT last_sequence FROM agent_memory_cursor WHERE context_id='" + key + "'").equals("1"));
            } finally { c.rollback(); }
            require(scalar(s, "SELECT COUNT(*) FROM agent_memory_cursor WHERE context_id='" + key + "'").equals("0"));
            denied(s, "SELECT * FROM bk_auth.auth_user_role LIMIT 0", 1142);
            denied(s, "SELECT * FROM bk_rag.rag_document_state LIMIT 0", 1142);
            denied(s, "SELECT * FROM bk_schema_migration LIMIT 0", 1142);
            denied(s, "SELECT * FROM agent_planner_log LIMIT 0", 1142);
            denied(s, "SELECT * FROM agent_skill_snapshot LIMIT 0", 1142);
            denied(s, "UPDATE agent_task_artifact SET deleted=1 WHERE FALSE", 1142);
            denied(s, "DELETE FROM agent_event_audit WHERE FALSE", 1142);
            // 只针对当前连接的临时表，若错授权限也不会持久化对象。
            denied(s, "CREATE TEMPORARY TABLE r01_agent_denial_probe(id INT)", 1044);
            System.out.println("Windows JDBC OK: exact account, r01 UUID, TLS, INSERT/UPDATE/SELECT, rollback and 8 denials");
        }
    }
}
