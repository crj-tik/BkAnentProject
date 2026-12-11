import java.sql.DriverManager;
import java.util.HashSet;
import java.util.Set;

class PackagedSaleRollbackGrants {
    public static void main(String[] args) throws Exception {
        expectSelectOnly(args[0], "bk_sale_agent_reader", "BK_SALE_AGENT_MYSQL_READ_PW", "bk_agent");
        expectSelectOnly(args[1], "bk_sale_reader", "BK_SALE_MYSQL_READ_PW", "bk_marketing");
        System.out.println("PACKAGED_ROLLBACK_READONLY_GRANTS_OK");
    }

    private static void expectSelectOnly(String url, String user, String passwordVariable, String schema) throws Exception {
        // 必须由数据库拒绝一切跨库读和业务写，不能只靠驱动声明只读。
        String principal = "`" + user + "`@`127.0.0.1`";
        var expected = Set.of("GRANT USAGE ON *.* TO " + principal,
                "GRANT SELECT ON `" + schema + "`.* TO " + principal);
        try (var db = DriverManager.getConnection(url, user, System.getenv(passwordVariable));
             var stmt = db.createStatement(); var rows = stmt.executeQuery("SHOW GRANTS")) {
            var observed = new HashSet<String>();
            while (rows.next()) observed.add(rows.getString(1));
            if (!observed.equals(expected)) throw new AssertionError("回退账号并非预期的各自单库只读账号");
        }
    }
}
