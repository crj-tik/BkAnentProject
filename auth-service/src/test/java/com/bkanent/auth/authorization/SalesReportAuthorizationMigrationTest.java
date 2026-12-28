package com.bkanent.auth.authorization;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Set;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class SalesReportAuthorizationMigrationTest {
    @Test void exactRolesOnlyAndNoRevokedGrantRestoredOnRepeat() throws Exception {
        var fixture=new AuthorizationRepositoryTest();
        fixture.setup();
        var db=fixture.jdbc;
        db.update("INSERT INTO auth_role(id,role_code,role_name) VALUES (51,'BROKER','经纪'),(52,'MANAGER','经理'),(53,'ADMIN','管理')");
        db.update("UPDATE auth_authorization_policy SET role_only_mode=1");
        db.update("INSERT INTO auth_user_role(user_id,role_id) VALUES (1,51),(2,52),(3,53)");
        var own="business.sales.report.read.own";
        var store="business.sales.report.read.store";
        var all="business.sales.report.read.all";
        var rank="business.sales.ranking.read.store";
        String sql=Files.readString(Path.of("../sql/migrations/20261228_sales_report_authorization.sql"))
                .replaceAll("(?m)^--.*$","").replace("USE bk_auth;","")
                .replace("START TRANSACTION","SET AUTOCOMMIT FALSE").replace("BINARY ","")
                .replace("JSON_OBJECT('userId',s.user_id,'permissionRevision',s.permission_revision,\n                           'credentialEpoch',s.credential_epoch,'status',s.status)",
                        "JSON_OBJECT('userId':s.user_id,'permissionRevision':s.permission_revision,'credentialEpoch':s.credential_epoch,'status':s.status)");
        // 只适配 H2 事务与 JSON 方言，真实 MySQL fresh/upgrade 门禁保留。
        for(int round=0;round<2;round++){
            try(var cn=db.getDataSource().getConnection();var st=cn.createStatement()){
                for(String stmt:sql.split(";"))if(!stmt.isBlank())st.execute(stmt);
            }
            var broker=fixture.repository.snapshot(1,Instant.now()).orElseThrow();
            var manager=fixture.repository.snapshot(2,Instant.now()).orElseThrow();
            var admin=fixture.repository.snapshot(3,Instant.now()).orElseThrow();
            assertEquals(round==0,broker.permissions().contains(own));
            assertTrue(broker.permissions().contains(rank));
            assertFalse(broker.permissions().contains(store));
            assertTrue(manager.permissions().contains(own));
            assertEquals(round==0,manager.permissions().contains(store));
            assertTrue(manager.permissions().contains(rank));
            for(var p:Set.of(own,store,all,rank)) assertFalse(admin.permissions().contains(p));
            assertFalse(broker.permissions().contains(all));assertFalse(manager.permissions().contains(all));
            assertEquals(2,broker.permissionRevision());assertEquals(2,manager.permissionRevision());
            if(round==0){
                db.update("DELETE FROM auth_role_permission WHERE role_id=51 AND permission_code=?",own);
                db.update("DELETE FROM auth_role_permission WHERE role_id=52 AND permission_code=?",store);
            }
        }
        assertEquals(db.queryForObject("SELECT COUNT(*) FROM auth_user_authorization_state",Integer.class),
                db.queryForObject("SELECT COUNT(*) FROM auth_authorization_outbox WHERE reason='CATALOG_CHANGE' AND event_id LIKE 'sales-report-auth-%'",Integer.class));
        assertEquals(4,db.queryForObject("SELECT COUNT(*) FROM auth_permission WHERE domain='business' AND active=1 AND permission_code LIKE 'business.sales.%'",Integer.class));
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM auth_authorization_migration WHERE migration_id='20261228_sales_report_authorization'",Integer.class));
    }
}
