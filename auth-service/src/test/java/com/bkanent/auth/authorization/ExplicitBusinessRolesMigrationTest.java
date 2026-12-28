package com.bkanent.auth.authorization;

import com.bkanent.common.authz.AuthzOperationPolicy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import static org.junit.jupiter.api.Assertions.*;

/** 运行受管迁移的业务语句，H2 只适配会话变量、字符集及 JSON 方言，真实 InnoDB 仍需上线核验。 */
class ExplicitBusinessRolesMigrationTest {
    private static final List<String> MANAGER=List.of("agent.chat.use","agent.workflow.read","agent.workflow.artifact.read",
            "notification.message.read.own","notification.message.mark-read.own");
    private AuthorizationRepositoryTest fx;
    private JdbcTemplate db;
    @BeforeEach void setup() throws Exception {
        fx=new AuthorizationRepositoryTest(); fx.setup(); db=fx.jdbc;
        db.update("INSERT INTO auth_authorization_migration(migration_id) VALUES ('20261028_baseline_permission_retirement')");
        db.update("INSERT INTO auth_role(id,role_code,role_name) VALUES (51,'BROKER','经纪'),(52,'MANAGER','经理'),(53,'ADMIN','管理'),(54,'PLATFORM_ADMIN','平台管理'),(55,'SPECIALTY','专项')");
        db.update("UPDATE auth_authorization_policy SET role_only_mode=1");
        db.update("INSERT INTO auth_user_role(user_id,role_id) VALUES (1,51),(2,52),(3,54)");
        // 夹具原有在用的动态角色授权保持不动；其余25项模拟历史450停用后的目录。
        for (String c:AuthzOperationPolicy.formerBaselineOperations()) {
            if ("listing.read".equals(c)) continue;
            String[] parts=c.split("\\.",2); boolean comparison="compare".equals(parts[0]);
            db.update("INSERT INTO auth_permission(permission_code,domain,operation,active,version) VALUES (?,?,?,0,4)",
                    c,comparison?"listing":parts[0],comparison?"comparison."+parts[1]:parts[1]);
        }
    }
    private void run() throws Exception {
        String script=Files.readString(Path.of("../sql/migrations/20261228_explicit_business_roles.sql"))
                .replaceAll("(?m)^--.*$","").replace("USE bk_auth;","").replace("START TRANSACTION","SET AUTOCOMMIT FALSE")
                .replace("CREATE TEMPORARY TABLE","CREATE LOCAL TEMPORARY TABLE").replace("DROP TEMPORARY TABLE","DROP TABLE")
                .replace(" CHARACTER SET ascii COLLATE ascii_bin","").replace("BINARY ","")
                .replace("JSON_OBJECT('userId',s.user_id,'permissionRevision',s.permission_revision,\n        'credentialEpoch',s.credential_epoch,'status',s.status)",
                        "JSON_OBJECT('userId':s.user_id,'permissionRevision':s.permission_revision,'credentialEpoch':s.credential_epoch,'status':s.status)");
        try (var cn=db.getDataSource().getConnection();var st=cn.createStatement()) {
            for(String stmt:script.split(";")) if(!stmt.isBlank()) st.execute(stmt);
        }
    }
    @Test void approvedRolesOnlyAndSecondRunDoNotReplayOrOverwriteCurrentRoleConfiguration() throws Exception {
        run();
        assertEquals(AuthzOperationPolicy.formerBaselineOperations(),fx.repository.snapshot(1,java.time.Instant.parse("2026-12-28T00:00:00Z")).orElseThrow().permissionSet());
        assertEquals(Set.copyOf(MANAGER),fx.repository.snapshot(2,java.time.Instant.parse("2026-12-28T00:00:00Z")).orElseThrow().permissionSet());
        assertEquals(Set.of(),fx.repository.snapshot(3,java.time.Instant.parse("2026-12-28T00:00:00Z")).orElseThrow().permissionSet());
        assertEquals(3,db.queryForObject("SELECT count(*) FROM auth_authorization_outbox WHERE reason='CATALOG_CHANGE'",Integer.class));
        assertEquals(2,fx.repository.snapshot(1,java.time.Instant.parse("2026-12-28T00:00:00Z")).orElseThrow().permissionRevision());
        db.update("DELETE FROM auth_role_permission WHERE role_id=51 AND permission_code='listing.create'");
        run();
        assertFalse(fx.repository.snapshot(1,java.time.Instant.parse("2026-12-28T00:00:00Z")).orElseThrow().permissionSet().contains("listing.create"));
        assertEquals(2,fx.repository.snapshot(1,java.time.Instant.parse("2026-12-28T00:00:00Z")).orElseThrow().permissionRevision());
        assertEquals(3,db.queryForObject("SELECT count(*) FROM auth_authorization_outbox WHERE reason='CATALOG_CHANGE'",Integer.class));
        assertEquals(1,db.queryForObject("SELECT count(*) FROM auth_role_permission WHERE role_id=10 AND permission_code='listing.read'",Integer.class));
    }
    @Test void unrelatedDormantGrantNeedsExplicitDecisionAndChangesNothing() throws Exception {
        db.update("INSERT INTO auth_role_permission VALUES (55,'listing.create')");
        run();
        assertEquals(0,db.queryForObject("SELECT active FROM auth_permission WHERE permission_code='listing.create'",Integer.class));
        assertTrue(fx.repository.snapshot(1,java.time.Instant.parse("2026-12-28T00:00:00Z")).orElseThrow().permissionSet().isEmpty());
        assertEquals(1,fx.repository.snapshot(1,java.time.Instant.parse("2026-12-28T00:00:00Z")).orElseThrow().permissionRevision());
        assertEquals(0,db.queryForObject("SELECT count(*) FROM auth_authorization_migration WHERE migration_id='20261228_explicit_business_roles'",Integer.class));
    }
}
