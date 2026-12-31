package com.bkanent.auth.authorization;

import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** 使用原 Auth 角色仓库与原受管 SQL，零默认授予和既有授权/绑定历史在重复执行后保持。 */
class StudioV3AuthorizationMigrationCompatibilityTest {
    @Test void additiveGrantLedgerAndPureGenerationCatalogueNeverGrantRoleOrUser()throws Exception{
        var f=new AuthorizationRepositoryTest();f.setup();var db=f.jdbc;
        db.update("UPDATE auth_authorization_policy SET role_only_mode=1 WHERE policy_id=1");
        db.update("INSERT INTO auth_user_role(user_id,role_id) VALUES(1,10),(2,20),(3,20)");
        Path root=Path.of(System.getProperty("maven.multiModuleProjectDirectory","..")).toAbsolutePath();
        Path sql=root.resolve("sql/migrations");
        var bindingSql=Files.readString(sql.resolve("20261026_authorization_execution_binding.sql")).replace("USE bk_auth;","")
                .replaceAll("CHARACTER SET (ascii|utf8mb4) COLLATE (ascii|utf8mb4)_bin","").replace(" ENGINE=InnoDB","");
        db.execute(bindingSql);
        String hash="a".repeat(64);
        db.update("""
            INSERT INTO auth_authorization_execution_binding(ingress_request_hash,tuple_hash,actor_id,caller,run_id,session_id,policy_digest,operations_hash,execution_hash,expires_at,hard_deadline)
            VALUES(?,?,1,'agent-service','original-run','original-session',?,?,?,100,200)
            """,hash,hash,hash,hash,hash);
        var oldBinding=db.queryForList("SELECT * FROM auth_authorization_execution_binding ORDER BY ingress_request_hash");
        var grants=db.queryForList("SELECT * FROM auth_role_permission ORDER BY role_id,permission_code");
        var assignments=db.queryForList("SELECT * FROM auth_user_role ORDER BY user_id,role_id");
        var userState=db.queryForList("SELECT * FROM auth_user_authorization_state ORDER BY user_id");
        var oldPerms=db.queryForList("SELECT * FROM auth_permission ORDER BY permission_code");
        var now=Instant.parse("2026-12-30T00:00:00Z");
        var before=new ArrayList<Object>();
        for(long u:List.of(1L,2L,3L))before.add(f.repository.snapshot(u,now).orElseThrow());
        var newBinding=Files.readString(sql.resolve("20261230_auth_studio_listing_submission.sql")).replace("USE bk_auth;","")
                .replaceAll("CHARACTER SET ascii COLLATE ascii_bin","").replace(" ENGINE=InnoDB","");
        var newScoped=Files.readString(sql.resolve("20261230_auth_studio_scoped_action.sql")).replace("USE bk_auth;","")
                .replaceAll("CHARACTER SET ascii COLLATE ascii_bin","").replace(" ENGINE=InnoDB","");
        var newApproval=Files.readString(sql.resolve("20261231_auth_studio_scoped_approval.sql")).replace("USE bk_auth;","")
                .replaceAll("CHARACTER SET ascii COLLATE ascii_bin","").replace(" ENGINE=InnoDB","");
        var pure=Files.readString(sql.resolve("20261230_studio_v3_marketing_generation_permission.sql"))
                .replaceAll("(?m)^--.*$","").replace("USE bk_auth;","").replace("START TRANSACTION","SET AUTOCOMMIT FALSE");
        for(int pass=0;pass<3;pass++){
            db.execute(newBinding);db.execute(newScoped);db.execute(newApproval);
            try(var cn=db.getDataSource().getConnection();var st=cn.createStatement()){
                for(String q:pure.split(";"))if(!q.isBlank())st.execute(q);
            }
            assertEquals(grants,db.queryForList("SELECT * FROM auth_role_permission ORDER BY role_id,permission_code"));
            assertEquals(assignments,db.queryForList("SELECT * FROM auth_user_role ORDER BY user_id,role_id"));
            assertEquals(userState,db.queryForList("SELECT * FROM auth_user_authorization_state ORDER BY user_id"));
            assertEquals(oldPerms,db.queryForList("SELECT * FROM auth_permission WHERE permission_code<>'marketing.draft.generate.own' ORDER BY permission_code"));
            assertEquals(oldBinding,db.queryForList("SELECT * FROM auth_authorization_execution_binding ORDER BY ingress_request_hash"));
            assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM auth_role_permission WHERE permission_code='marketing.draft.generate.own'",Integer.class));
            assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM auth_permission WHERE permission_code='marketing.draft.generate.own' AND domain='marketing' AND operation='draft.generate.own' AND active=1 AND version=1",Integer.class));
            assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM auth_authorization_migration WHERE migration_id='20261230_studio_v3_marketing_generation_permission'",Integer.class));
            for(int i=0;i<3;i++){
                var current=f.repository.snapshot(i+1,now).orElseThrow();
                assertEquals(before.get(i),current);
                assertFalse(current.permissions().contains("marketing.draft.generate.own"));
            }
            // 只测试实际新表的精确外键及再执行保留，不把合成迁移行当成授权签发。
            if(pass==0){
                db.update("INSERT INTO auth_studio_listing_submission(actor_id,run_id,work_id,ingress_hash,command_digest) VALUES(1,'original-run','original-work',?,?)",hash,hash);
                db.update("INSERT INTO auth_studio_scoped_action(actor_id,run_id,work_id,ingress_hash,command_digest) VALUES(1,'original-run','original-work',?,?)",hash,hash);
                db.update("INSERT INTO auth_studio_scoped_approval(actor_id,run_id,work_id,session_id,ingress_hash,intent_hash,approval_hash,body_hash,original_at) VALUES(1,'original-run','original-work','original-session',?,?,?,?,100)",hash,hash,hash,hash);
            }
            assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM auth_studio_scoped_approval WHERE run_id='original-run' AND work_id='original-work' AND ingress_hash=?",Integer.class,hash));
            assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM auth_studio_scoped_action WHERE run_id='original-run' AND work_id='original-work' AND ingress_hash=?",Integer.class,hash));
            assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM auth_studio_listing_submission WHERE run_id='original-run' AND work_id='original-work' AND ingress_hash=?",Integer.class,hash));
        }
        // 原角色模式不因目录迁移倒退；旧业务管理员标志不产生本次新权限。
        assertEquals(1,db.queryForObject("SELECT role_only_mode FROM auth_authorization_policy WHERE policy_id=1",Integer.class));
        System.out.println("V3_P5_H2_AUTH_4_MIGRATIONS_3_PASSES_PURE_CATALOGUE_ZERO_ROLE_GRANTS_OLD_SNAPSHOTS_AND_BINDING_PRESERVED_OK");
    }
}
