package com.bkanent.auth.authorization;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Set;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ReviewAuthorizationMigrationTest {
    private static final Set<String> STORE=Set.of("business.review.create.store","business.review.read.store",
            "business.review.plan.write.store","business.review.plan.confirm.store","business.review.observation.read.store");
    private static final String OWN_READ="business.review.action.read.own",OWN_FEEDBACK="business.review.action.feedback.own",
            EXPERIENCE="business.review.experience.read",RATING="business.review.experience.feedback.own",
            GOVERNANCE="business.review.experience.governance.review",RETIRED="business.review.action.feedback.store";

    @Test
    void confirmedCurrentRoleMatrixOnlyAndNoRestoreOnRepeat() throws Exception {
        var fixture=new AuthorizationRepositoryTest();fixture.setup();var db=fixture.jdbc;
        db.update("INSERT INTO auth_role(id,role_code,role_name,active,deleted) VALUES(51,'BROKER','经纪',1,0),(52,'MANAGER','经理',1,0),(53,'ADMIN','系统管理员',1,0),(54,'PLATFORM_ADMIN','平台管理',1,0),(55,'SPECIAL_QA','专项',1,0)");
        db.update("UPDATE auth_authorization_policy SET role_only_mode=1");
        db.update("INSERT INTO auth_user_role(user_id,role_id) VALUES(1,51),(2,52),(3,53)");
        for(var permission:STORE)db.update("INSERT INTO auth_permission(permission_code,domain,operation) VALUES (?,'business',?)",permission,permission.substring("business.".length()));
        db.update("INSERT INTO auth_permission(permission_code,domain,operation) VALUES(?,'business','review.action.feedback.store')",RETIRED);
        db.update("INSERT INTO auth_role_permission VALUES(52,?),(55,?)",RETIRED,RETIRED);
        for(int round=0;round<2;round++){
            migrate(db,"20261228_review_action_authorization");
            migrate(db,"20261228_review_experience_authorization");
            for(var p:STORE){
                assertEquals(p.equals("business.review.read.store")&&round==1?0:1,grants(db,52,p),p);
                assertEquals(0,grants(db,51,p));assertEquals(0,grants(db,53,p));assertEquals(0,grants(db,54,p));assertEquals(0,grants(db,55,p));
            }
            for(var p:Set.of(OWN_READ,OWN_FEEDBACK)){
                assertEquals(p.equals(OWN_FEEDBACK)&&round==1?0:1,grants(db,51,p),p);assertEquals(1,grants(db,52,p));
                assertEquals(0,grants(db,53,p));assertEquals(0,grants(db,54,p));assertEquals(0,grants(db,55,p));
            }
            for(var p:Set.of(EXPERIENCE,RATING)){
                for(long role:Set.of(51L,52L,53L,54L))assertEquals(p.equals(RATING)&&role==53&&round==1?0:1,grants(db,role,p));
                assertEquals(0,grants(db,55,p));
            }
            assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM auth_role_permission WHERE permission_code=?",Integer.class,GOVERNANCE));
            assertEquals(0,db.queryForObject("SELECT active FROM auth_permission WHERE permission_code=?",Integer.class,RETIRED));
            assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM auth_role_permission WHERE permission_code=?",Integer.class,RETIRED));
            var broker=fixture.repository.snapshot(1,Instant.now()).orElseThrow();
            var manager=fixture.repository.snapshot(2,Instant.now()).orElseThrow();
            assertEquals(3,broker.permissionRevision());assertEquals(3,manager.permissionRevision());
            assertTrue(broker.permissions().contains(OWN_READ));assertFalse(broker.permissions().contains("business.review.read.store"));
            assertEquals(round==0,broker.permissions().contains(OWN_FEEDBACK));assertEquals(round==0,manager.permissions().contains("business.review.read.store"));
            assertFalse(fixture.repository.snapshot(3,Instant.now()).orElseThrow().permissions().contains(GOVERNANCE));
            if(round==0){
                db.update("DELETE FROM auth_role_permission WHERE role_id=51 AND permission_code=?",OWN_FEEDBACK);
                db.update("DELETE FROM auth_role_permission WHERE role_id=52 AND permission_code='business.review.read.store'");
                db.update("DELETE FROM auth_role_permission WHERE role_id=53 AND permission_code=?",RATING);
            }
        }
        assertEquals(2,db.queryForObject("SELECT COUNT(*) FROM auth_authorization_migration WHERE migration_id IN ('20261228_review_action_authorization','20261228_review_experience_authorization')",Integer.class));
        assertEquals(2*db.queryForObject("SELECT COUNT(*) FROM auth_user_authorization_state",Integer.class),
                db.queryForObject("SELECT COUNT(*) FROM auth_authorization_outbox WHERE reason='CATALOG_CHANGE' AND event_id LIKE 'review-%-auth-%'",Integer.class));
        System.out.println("SALES33_REVIEW_ACTION_AND_EXPERIENCE_ROLE_MIGRATION_OK");
    }
    private static int grants(org.springframework.jdbc.core.JdbcTemplate db,long role,String permission){
        return db.queryForObject("SELECT COUNT(*) FROM auth_role_permission WHERE role_id=? AND permission_code=?",Integer.class,role,permission);
    }
    private static void migrate(org.springframework.jdbc.core.JdbcTemplate db,String name)throws Exception{
        // 仅替换本地 H2 事务与 JSON 方言，真实 MySQL fresh/upgrade 仍为上线门禁。
        String sql=Files.readString(Path.of("../sql/migrations/"+name+".sql"))
                .replaceAll("(?m)^--.*$","").replace("USE bk_auth;","")
                .replace("START TRANSACTION","SET AUTOCOMMIT FALSE").replace("BINARY ","")
                .replace("JSON_OBJECT('userId',s.user_id,'permissionRevision',s.permission_revision,\n                           'credentialEpoch',s.credential_epoch,'status',s.status)",
                        "JSON_OBJECT('userId':s.user_id,'permissionRevision':s.permission_revision,'credentialEpoch':s.credential_epoch,'status':s.status)");
        try(var cn=db.getDataSource().getConnection();var st=cn.createStatement()){
            for(String statement:sql.split(";"))if(!statement.isBlank())st.execute(statement);
        }
    }
}
