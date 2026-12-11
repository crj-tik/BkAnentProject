import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;

class PackagedNativeAuthLedger {
    public static void main(String[] args) throws Exception {
        var expected = new ObjectMapper().readTree(Path.of(args[1]).toFile());
        try (var db = DriverManager.getConnection(args[0], "bk_sale_auth_reader", System.getenv("BK_SALE_AUTH_MYSQL_READ_PW"))) {
            db.setReadOnly(true);
            // 核对撤权后的版本与原事件；会话凭据不变，历史签发不能恢复已撤角色。
            exact(db, 0, "SELECT COUNT(*) FROM auth_user_role WHERE user_id=108");
            exact(db, 1, """
                    SELECT COUNT(*) FROM auth_user_authorization_state
                    WHERE user_id=108 AND status='ACTIVE' AND permission_revision=? AND credential_epoch=?
                    """, expected.path("permissionRevision").asLong(), expected.path("credentialEpoch").asLong());
            exact(db, 1, """
                    SELECT COUNT(*) FROM auth_authorization_audit a JOIN auth_authorization_outbox o ON o.event_id=a.event_id
                    WHERE a.event_id=? AND a.actor_id=101 AND a.target_id=108 AND a.target_type='USER'
                      AND a.action='USER_ROLES_REPLACED' AND o.reason='USER_ROLES_REPLACED'
                    """, expected.path("eventId").asText());
            exact(db, 2, "SELECT COUNT(*) FROM auth_role WHERE role_code IN ('ADMIN','BROKER')");
        }
        System.out.println("PACKAGED_NATIVE_AUTH_REVOCATION_LEDGER_OK");
    }

    private static void exact(Connection db, int expected, String sql, Object... values) throws Exception {
        try (var query = db.prepareStatement(sql)) {
            for (int i = 0; i < values.length; i++) query.setObject(i + 1, values[i]);
            try (var rows = query.executeQuery()) {
                if (!rows.next() || rows.getInt(1) != expected) throw new AssertionError("撤权回执、审计和签发状态未对齐");
            }
        }
    }
}
