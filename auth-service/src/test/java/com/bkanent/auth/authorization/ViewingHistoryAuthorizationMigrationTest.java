package com.bkanent.auth.authorization;

import com.bkanent.common.authz.ViewingHistoryReviewProof;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ViewingHistoryAuthorizationMigrationTest {
    @Test void reviewExplicitManagerGrantAndNoRegrantOnRerun() throws Exception {
        var fixture=new AuthorizationRepositoryTest();
        fixture.setup();
        var db=fixture.jdbc;
        db.update("INSERT INTO auth_role(id,role_code,role_name) VALUES (51,'BROKER','经纪'),(52,'MANAGER','经理'),(53,'ADMIN','管理')");
        db.update("UPDATE auth_authorization_policy SET role_only_mode=1");
        db.update("INSERT INTO auth_user_role(user_id,role_id) VALUES (1,51),(2,52),(3,53)");
        String migration=Files.readString(Path.of("../sql/migrations/20261228_customer_viewing_history_authorization.sql"))
                .replaceAll("(?m)^--.*$","").replace("USE bk_auth;","").replace("START TRANSACTION","SET AUTOCOMMIT FALSE")
                .replace("BINARY ","")
                .replace("JSON_OBJECT('userId', s.user_id,\n                              'permissionRevision', s.permission_revision,\n                              'credentialEpoch', s.credential_epoch,\n                              'status', s.status)",
                        "JSON_OBJECT('userId':s.user_id,'permissionRevision':s.permission_revision,'credentialEpoch':s.credential_epoch,'status':s.status)");
        // H2 只适配事务/JSON 方言，不替代真实 MySQL 初始化门禁。
        for(int i=0;i<2;i++) {
            try(var cn=db.getDataSource().getConnection();var st=cn.createStatement()) {
                for(String statement:migration.split(";"))if(!statement.isBlank())st.execute(statement);
            }
            assertEquals(i==0?1:0,db.queryForObject("SELECT COUNT(*) FROM auth_role_permission WHERE permission_code=? AND role_id=52",
                    Integer.class,ViewingHistoryReviewProof.REVIEW));
            assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM auth_role_permission WHERE permission_code=? AND role_id<>52",
                    Integer.class,ViewingHistoryReviewProof.REVIEW));
            assertEquals(2,fixture.repository.snapshot(2,Instant.now()).orElseThrow().permissionRevision());
            assertEquals(i==0,fixture.repository.snapshot(2,Instant.now()).orElseThrow().permissions().contains(ViewingHistoryReviewProof.REVIEW));
            if(i==0)db.update("DELETE FROM auth_role_permission WHERE role_id=52 AND permission_code=?",ViewingHistoryReviewProof.REVIEW);
        }
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM auth_authorization_migration WHERE migration_id='20261228_customer_viewing_history_authorization'",Integer.class));
    }
    @Test void anomalyExplicitManagerGrantAndNoRegrantOnRerun() throws Exception {
        var fixture=new AuthorizationRepositoryTest();
        fixture.setup();
        var db=fixture.jdbc;
        db.update("INSERT INTO auth_role(id,role_code,role_name) VALUES (51,'BROKER','经纪'),(52,'MANAGER','经理'),(53,'ADMIN','管理')");
        db.update("UPDATE auth_authorization_policy SET role_only_mode=1");
        db.update("INSERT INTO auth_user_role(user_id,role_id) VALUES (1,51),(2,52),(3,53)");
        String migration=Files.readString(Path.of("../sql/migrations/20261228_customer_viewing_anomaly_authorization.sql"))
                .replaceAll("(?m)^--.*$","").replace("USE bk_auth;","").replace("START TRANSACTION","SET AUTOCOMMIT FALSE")
                .replace("BINARY ","")
                .replace("JSON_OBJECT('userId', s.user_id,\n                              'permissionRevision', s.permission_revision,\n                              'credentialEpoch', s.credential_epoch,\n                              'status', s.status)",
                        "JSON_OBJECT('userId':s.user_id,'permissionRevision':s.permission_revision,'credentialEpoch':s.credential_epoch,'status':s.status)");
        // H2 只适配事务/JSON 方言，不替代真实 MySQL 初始化门禁。
        for(int i=0;i<2;i++) {
            try(var cn=db.getDataSource().getConnection();var st=cn.createStatement()) {
                for(String statement:migration.split(";"))if(!statement.isBlank())st.execute(statement);
            }
            assertEquals(i==0?1:0,db.queryForObject("SELECT COUNT(*) FROM auth_role_permission WHERE permission_code=? AND role_id=52",
                    Integer.class,ViewingHistoryReviewProof.ANOMALY_READ));
            assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM auth_role_permission WHERE permission_code=? AND role_id<>52",
                    Integer.class,ViewingHistoryReviewProof.ANOMALY_READ));
            assertEquals(2,fixture.repository.snapshot(2,Instant.now()).orElseThrow().permissionRevision());
            assertEquals(i==0,fixture.repository.snapshot(2,Instant.now()).orElseThrow().permissions().contains(ViewingHistoryReviewProof.ANOMALY_READ));
            if(i==0)db.update("DELETE FROM auth_role_permission WHERE role_id=52 AND permission_code=?",ViewingHistoryReviewProof.ANOMALY_READ);
        }
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM auth_authorization_migration WHERE migration_id='20261228_customer_viewing_anomaly_authorization'",Integer.class));
    }
}
