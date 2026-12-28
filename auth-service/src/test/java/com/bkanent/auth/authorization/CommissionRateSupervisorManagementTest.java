package com.bkanent.auth.authorization;

import com.bkanent.auth.config.AuthTokenProperties;
import com.bkanent.auth.entity.UserAccountEntity;
import com.bkanent.auth.service.AuthTokenService;
import com.bkanent.auth.service.InMemoryTokenRevocationStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.web.server.ResponseStatusException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.*;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class CommissionRateSupervisorManagementTest {
    private JdbcTemplate db;
    private AuthorizationRepository repository;
    private CommissionRateSupervisorManagement service;
    private AuthTokenService tokens;
    private ManualClock clock;
    private static final String CONFIG=CommissionRateSupervisorManagement.CONFIG,REVIEW=CommissionRateSupervisorManagement.REVIEW;
    private static class ManualClock extends Clock {
        private Instant now;ManualClock(Instant now){this.now=now;}
        public Instant instant(){return now;}public ZoneId getZone(){return ZoneOffset.UTC;}
        public Clock withZone(ZoneId zone){return Clock.fixed(now,zone);}
        void advance(long seconds){now=now.plusSeconds(seconds);}
    }
    @BeforeEach void setup()throws Exception{
        var f=new AuthorizationRepositoryTest();f.setup();db=f.jdbc;
        repository=new AuthorizationRepository(db,new DataSourceTransactionManager(db.getDataSource()),true);
        clock=new ManualClock(Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS));
        db.update("UPDATE auth_authorization_policy SET role_only_mode=1");
        for(long i=4;i<=7;i++){
            db.update("INSERT INTO user_account(id,username,password_hash,display_name,role_code,tenant_code,business_admin) VALUES (?,?, 'synthetic','合成员工','UNKNOWN','test',0)",i,"test"+i);
            db.update("INSERT INTO auth_user_authorization_state(user_id,status) VALUES (?,'ACTIVE')",i);
        }
        db.update("""
            INSERT INTO auth_org_unit(id,org_code,org_name,org_type,parent_id,store_business_id,revision) VALUES
            (100,'C','合成公司','COMPANY',NULL,NULL,1),(101,'A','合成店','STORE',100,501,4),
            (102,'D','合成职能','DEPARTMENT',100,NULL,7),(200,'X','隔离另一公司','COMPANY',NULL,NULL,1),
            (201,'Y','隔离店','STORE',200,601,1)
            """);
        for(long i=1;i<=7;i++){
            long org=i==1?101:i==5?201:i==7?100:102;
            db.update("INSERT INTO auth_org_membership(id,user_id,org_id,is_primary,status,valid_from) VALUES(?,?,?,1,'ACTIVE',?)",70+i,i,org,java.sql.Timestamp.from(clock.instant().minusSeconds(60)));
        }
        db.update("INSERT INTO auth_user_business_identity(user_id,identity_type,identity_id) VALUES(1,'BROKER',901)");
        String ddl=Files.readString(Path.of("../sql/migrations/20261228_auth_commission_rate_supervisor.sql"));
        // 使用受管实际MySQL DDL和权限迁移，只适配H2的数据库名/JSON参数语法。
        String sql=ddl.replaceAll("(?m)^--.*$","").replace("USE bk_auth;","").replace("START TRANSACTION","SET AUTOCOMMIT FALSE")
                .replace(" CHARACTER SET ascii COLLATE ascii_bin","").replace(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4","")
                .replace("JSON_OBJECT('userId',s.user_id,'permissionRevision',s.permission_revision,'credentialEpoch',s.credential_epoch,'status',s.status)",
                         "JSON_OBJECT('userId':s.user_id,'permissionRevision':s.permission_revision,'credentialEpoch':s.credential_epoch,'status':s.status)");
        for(int i=0;i<2;i++)try(var cn=db.getDataSource().getConnection();var st=cn.createStatement()){
            for(var stmt:sql.split(";"))if(!stmt.isBlank())st.execute(stmt);
        }
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM auth_authorization_migration WHERE migration_id='20261228_auth_commission_rate_supervisor'",Integer.class));
        assertEquals(0,db.queryForObject("""
            SELECT COUNT(*) FROM auth_role_permission WHERE permission_code IN
            ('auth.commission.rate.supervisor.configure','auth.commission.rate.supervisor.review','listing.commission.rate.read.supervisor','listing.commission.rate.review.supervisor')
            """,Integer.class));
        db.update("INSERT INTO auth_permission(permission_code,domain,operation,active,version) VALUES('listing.commission.rate.review.store','listing','commission.rate.review.store',1,1)");
        role(51,1,"listing.commission.rate.review.store");
        role(52,2,"listing.commission.rate.read.supervisor","listing.commission.rate.review.supervisor");
        // 配置者同时有复核权，仍不得自行批准；另一真实用户拥有独立复核。
        role(53,3,CONFIG,REVIEW);role(54,4,REVIEW);role(55,5,CONFIG,REVIEW);role(56,6,"listing.commission.rate.read.supervisor","listing.commission.rate.review.supervisor");role(57,7,CONFIG);
        var p=new AuthTokenProperties();p.setSecret("synthetic-governance-test-key");
        tokens=new AuthTokenService(p,new InMemoryTokenRevocationStore());tokens.initialize();
        service=new CommissionRateSupervisorManagement(tokens,repository,clock);
    }
    private void role(long role,long user,String... permissions){
        db.update("INSERT INTO auth_role(id,role_code,role_name,active,assignable,deleted) VALUES(?,?,?,1,1,0)",role,"R"+role,"合成角色");
        for(String permission:permissions)db.update("INSERT INTO auth_role_permission(role_id,permission_code) VALUES(?,?)",role,permission);
        db.update("INSERT INTO auth_user_role(user_id,role_id,active) VALUES(?,?,1)",user,role);
    }
    private String token(long user){var e=new UserAccountEntity();e.setId(user);return tokens.issueAccessToken(e);}
    private CommissionRateSupervisorManagement.ProposalInput assign(String request,String superior,long version){
        return new CommissionRateSupervisorManagement.ProposalInput(request,"1",superior,version,"ASSIGN",clock.instant().minusSeconds(1),clock.instant().plusSeconds(3600),"合成真实直属关系");
    }
    private CommissionRateSupervisorManagement.ReviewInput review(CommissionRateSupervisorManagement.Relation r,String key,boolean approved){
        return new CommissionRateSupervisorManagement.ReviewInput(key,r.relationVersion(),r.proposalHash(),approved,"独立合成审核");
    }

    @Test void effectiveOnlyAfterDistinctReviewThenExactRevocationAndHistory(){
        String configurator=token(3),reviewer=token(4);
        var candidate=service.candidates(configurator,"1",10,null);
        assertEquals(1,candidate.items().size());assertTrue(candidate.items().get(0).canBeManager());
        assertEquals(0,candidate.items().get(0).latestVersion());assertNull(candidate.items().get(0).activeRelationId());
        assertTrue(service.candidates(configurator,"7",10,null).items().isEmpty());
        assertTrue(service.candidates(configurator,"5",10,null).items().isEmpty());
        assertThrows(ResponseStatusException.class,()->service.candidates(reviewer,"",10,null));
        var input=assign("config1","2",0);
        var pending=service.configure(configurator,input);
        assertEquals("PENDING",pending.status());assertFalse(pending.effective());assertFalse(pending.canReview());
        assertEquals(pending.relationId(),service.configure(configurator,input).relationId());
        assertThrows(ResponseStatusException.class,()->service.configure(configurator,assign("config1","6",0)));
        assertTrue(service.get(reviewer,pending.relationId()).canReview());
        assertThrows(ResponseStatusException.class,()->service.review(configurator,pending.relationId(),review(pending,"self",true)));
        assertThrows(ResponseStatusException.class,()->service.review(token(5),pending.relationId(),review(pending,"outside",true)));
        var active=service.review(reviewer,pending.relationId(),review(pending,"review1",true));
        assertEquals("ACTIVE",active.status());assertTrue(active.effective());assertEquals("4",active.reviewedBy());assertTrue(active.approved());
        assertEquals(active.relationId(),service.review(reviewer,pending.relationId(),review(pending,"review1",true)).relationId());
        assertThrows(ResponseStatusException.class,()->service.review(reviewer,pending.relationId(),review(pending,"review1",false)));
        var revoke=service.configure(configurator,new CommissionRateSupervisorManagement.ProposalInput("revoke","1",null,1L,"REVOKE",null,null,"撤回原直属关系"));
        assertTrue(service.get(reviewer,active.relationId()).effective());
        assertEquals(active.relationId(),revoke.priorRelationId());
        assertEquals("REVOCATION_APPLIED",service.review(reviewer,revoke.relationId(),review(revoke,"review-revoke",true)).status());
        assertEquals("REVOKED",service.get(reviewer,active.relationId()).status());assertFalse(service.get(reviewer,active.relationId()).effective());
        assertEquals(4,db.queryForObject("SELECT COUNT(*) FROM auth_authorization_audit WHERE action LIKE 'RATE_SUPERVISOR_%'",Integer.class));
        System.out.println("SALES34_SUPERVISOR_REAL_CONFIG_DISTINCT_REVIEW_REVOKE_HISTORY_OK");
    }

    @Test void staleProposalInvalidRelationshipAndExpiredOrMovedManagerCannotBeEffective(){
        String a=token(3),b=token(4);
        var first=service.configure(a,assign("x1","2",0));
        var next=service.configure(a,assign("x2","6",1));
        assertEquals("STALE",service.get(b,first.relationId()).status());
        assertThrows(ResponseStatusException.class,()->service.review(b,first.relationId(),review(first,"too-late",true)));
        var rejected=service.review(b,next.relationId(),review(next,"reject",false));assertFalse(rejected.effective());assertEquals("REJECTED",rejected.status());
        assertThrows(ResponseStatusException.class,()->service.configure(a,assign("outside","5",2)));
        assertThrows(ResponseStatusException.class,()->service.configure(a,assign("root-without-company","7",2)));
        var p=service.configure(a,new CommissionRateSupervisorManagement.ProposalInput("short","1","2",2L,"ASSIGN",
                clock.instant().minusSeconds(1),clock.instant().plusSeconds(10),"短期真实直属"));
        var r=service.review(b,p.relationId(),review(p,"short-reviewed",true));assertTrue(r.effective());
        clock.advance(11);assertFalse(service.get(b,r.relationId()).effective());
        // 当前有效店映射版本变化后，即使时间未过也不能冒充同一经理范围。
        var newRow=service.configure(a,assign("new-version","2",3));
        var current=service.review(b,newRow.relationId(),review(newRow,"new-reviewed",true));assertTrue(current.effective());
        db.update("UPDATE auth_org_unit SET revision=revision+1 WHERE id=101");assertFalse(service.get(b,current.relationId()).effective());
        db.update("DELETE FROM auth_role_permission WHERE role_id=54 AND permission_code=?",REVIEW);
        assertThrows(ResponseStatusException.class,()->service.list(b,10,null));
        System.out.println("SALES34_SUPERVISOR_STALE_SCOPE_EXPIRY_REVISION_AND_REVOKED_PERMISSION_OK");
    }
}
