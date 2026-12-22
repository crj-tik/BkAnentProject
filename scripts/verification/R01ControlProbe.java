import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.Set;

/** 仅在工作台一次性 JVM 中接收受限账号口令，不启动 Spring、不执行迁移。 */
public final class R01ControlProbe {
    private static final String ACCOUNT = "`rag_runtime`@`%`";

    public static void main(String[] args) throws Exception {
        String password = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8)).readLine();
        if (args.length != 0 || password == null || password.isBlank()) {
            throw new IllegalArgumentException("Expected password on stdin");
        }
        String url = "jdbc:mysql://mysql:3306/bk_rag?sslMode=REQUIRED&connectTimeout=5000&socketTimeout=5000";
        try (var db = DriverManager.getConnection(url, "rag_runtime", password);
             var statement = db.createStatement()) {
            db.setReadOnly(true);
            try (var row = statement.executeQuery("SELECT CURRENT_USER(), DATABASE()")) {
                if (!row.next() || !"rag_runtime@%".equals(row.getString(1)) || !"bk_rag".equals(row.getString(2))) {
                    throw new IllegalStateException("Unexpected database identity");
                }
            }
            // 整组比对，拒绝额外的库级权限、角色、授权选项及任一表缺权。
            var expected = new HashSet<>(Set.of("GRANT USAGE ON *.* TO " + ACCOUNT));
            for (String table : Set.of("rag_document_state", "rag_index_event")) {
                expected.add("GRANT SELECT, INSERT, UPDATE ON `bk_rag`.`" + table + "` TO " + ACCOUNT);
                try (var row = statement.executeQuery("SELECT COUNT(*) FROM " + table)) {
                    row.next();
                    System.out.printf("mysql:3306 bk_rag.%s rows=%d%n", table, row.getLong(1));
                }
            }
            try (var rows = statement.executeQuery("SHOW GRANTS")) {
                while (rows.next()) {
                    if (!expected.remove(rows.getString(1))) {
                        throw new IllegalStateException("Unexpected grant");
                    }
                }
            }
            if (!expected.isEmpty()) {
                throw new IllegalStateException("Missing grant");
            }
            try {
                statement.executeQuery("SELECT 1 FROM bk_schema_migration LIMIT 0");
                throw new IllegalStateException("Unexpected migration ledger access");
            } catch (SQLException denied) {
                if (denied.getErrorCode() != 1142) {
                    throw denied;
                }
            }
            System.out.println("rag_runtime TLS=required grants=SELECT,INSERT,UPDATE tables=2 ledger=denied");
        } catch (SQLException failure) {
            throw new IllegalStateException("JDBC failed, SQL error " + failure.getErrorCode());
        }
    }
}
