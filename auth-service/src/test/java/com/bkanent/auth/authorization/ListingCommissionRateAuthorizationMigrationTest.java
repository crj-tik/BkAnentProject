package com.bkanent.auth.authorization;

import com.bkanent.common.authz.ListingCommissionRateStoreReceipt;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Set;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ListingCommissionRateAuthorizationMigrationTest {
    @Test void exactIndependentRoleGrantsAndNoRevokedGrantRestoredOnRepeat()throws Exception{
        var fixture=new AuthorizationRepositoryTest();fixture.setup();var db=fixture.jdbc;
        db.update("INSERT INTO auth_role(id,role_code,role_name) VALUES (51,'BROKER','经纪'),(52,'MANAGER','经理'),(53,'ADMIN','管理')");
        db.update("UPDATE auth_authorization_policy SET role_only_mode=1");
        db.update("INSERT INTO auth_user_role(user_id,role_id) VALUES (1,51),(2,52),(3,53)");
        var own=Set.of(ListingCommissionRateStoreReceipt.READ_OWN,ListingCommissionRateStoreReceipt.REQUEST_OWN);
        var store=Set.of(ListingCommissionRateStoreReceipt.READ_STORE,ListingCommissionRateStoreReceipt.REVIEW_STORE);
        String sql=Files.readString(Path.of("../sql/migrations/20261228_listing_commission_rate_authorization.sql"))
                .replaceAll("(?m)^--.*$","").replace("USE bk_auth;","")
                .replace("START TRANSACTION","SET AUTOCOMMIT FALSE").replace("BINARY ","")
                .replace("JSON_OBJECT('userId',s.user_id,'permissionRevision',s.permission_revision,\n                           'credentialEpoch',s.credential_epoch,'status',s.status)",
                        "JSON_OBJECT('userId':s.user_id,'permissionRevision':s.permission_revision,'credentialEpoch':s.credential_epoch,'status':s.status)");
        for(int round=0;round<2;round++){
            try(var cn=db.getDataSource().getConnection();var st=cn.createStatement()){
                for(String stmt:sql.split(";"))if(!stmt.isBlank())st.execute(stmt);
            }
            var broker=fixture.repository.snapshot(1,Instant.now()).orElseThrow();
            var manager=fixture.repository.snapshot(2,Instant.now()).orElseThrow();
            var admin=fixture.repository.snapshot(3,Instant.now()).orElseThrow();
            for(var p:own){
                assertEquals(round==0||!p.equals(ListingCommissionRateStoreReceipt.REQUEST_OWN),broker.permissions().contains(p));
                assertFalse(manager.permissions().contains(p));assertFalse(admin.permissions().contains(p));
            }
            for(var p:store){
                assertEquals(round==0||!p.equals(ListingCommissionRateStoreReceipt.REVIEW_STORE),manager.permissions().contains(p));
                assertFalse(broker.permissions().contains(p));assertFalse(admin.permissions().contains(p));
            }
            assertFalse(broker.permissions().contains("listing.commission.issue.own"));
            assertFalse(manager.permissions().contains("listing.commission.issue.review.store"));
            assertEquals(2,broker.permissionRevision());assertEquals(2,manager.permissionRevision());
            if(round==0){
                db.update("DELETE FROM auth_role_permission WHERE role_id=51 AND permission_code=?",ListingCommissionRateStoreReceipt.REQUEST_OWN);
                db.update("DELETE FROM auth_role_permission WHERE role_id=52 AND permission_code=?",ListingCommissionRateStoreReceipt.REVIEW_STORE);
            }
        }
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM auth_authorization_migration WHERE migration_id='20261228_listing_commission_rate_authorization'",Integer.class));
        System.out.println("SALES34_RATE_EXPLICIT_ROLE_MIGRATION_NO_REGRANT_OK");
    }
}
