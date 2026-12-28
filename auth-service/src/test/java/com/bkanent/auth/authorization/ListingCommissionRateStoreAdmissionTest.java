package com.bkanent.auth.authorization;

import com.bkanent.auth.config.AuthAuthorizationProperties;
import com.bkanent.auth.config.AuthTokenProperties;
import com.bkanent.auth.rpc.AuthAuthorizationRpcServiceImpl;
import com.bkanent.auth.service.AuthTokenService;
import com.bkanent.auth.service.InMemoryTokenRevocationStore;
import com.bkanent.common.authz.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import static com.bkanent.common.authz.ListingCommissionRateStoreReceipt.*;
import static org.junit.jupiter.api.Assertions.*;

/** 实际Auth provider、真实目录关系和签名原Gateway请求；所有身份与来源仅为隔离合成数据。 */
class ListingCommissionRateStoreAdmissionTest {
    private JdbcTemplate jdbc;
    private AuthorizationRepository repository;
    private AuthAuthorizationRpcServiceImpl provider;
    private AuthAuthorizationProperties.TrustedCaller trusted;
    private KeyPair issuer,listing;
    private ManualClock clock;
    private Instant now;
    private static final String AUTH="rate-auth-test",LISTING="rate-listing-test";
    private final String source=UUID.randomUUID().toString(),proposal=UUID.randomUUID().toString();
    private record Bound(RequestBinding original,String credential,AuthzResponse ingress,CallerProof proof){}
    private static class ManualClock extends Clock {
        private Instant now;
        ManualClock(Instant now){this.now=now;}
        @Override public Instant instant(){return now;}
        @Override public ZoneId getZone(){return ZoneOffset.UTC;}
        @Override public Clock withZone(ZoneId z){return Clock.fixed(now,z);}
        void set(Instant at){now=at;}
    }

    @BeforeEach void setup()throws Exception{
        var f=new AuthorizationRepositoryTest();f.setup();jdbc=f.jdbc;
        repository=new AuthorizationRepository(jdbc,new DataSourceTransactionManager(jdbc.getDataSource()),true);
        // 使用本轮实际受管主管关系DDL，不从测试自建简化表或伪造目录读取结果。
        {
            var migration=java.nio.file.Path.of("../sql/migrations/20261228_auth_commission_rate_supervisor.sql");
            var sql=java.nio.file.Files.readString(migration);
            var tables=java.util.regex.Pattern.compile("CREATE TABLE IF NOT EXISTS [\\s\\S]+?;",java.util.regex.Pattern.CASE_INSENSITIVE).matcher(sql);
            int count=0;
            while(tables.find()){
                jdbc.execute(tables.group().replaceAll("CHARACTER SET ascii COLLATE ascii_bin","")
                        .replaceAll("ON UPDATE CURRENT_TIMESTAMP(?:\\(6\\))?","").replaceAll("ENGINE=InnoDB[^;]*",""));count++;
            }
            assertTrue(count>0);
        }
        now=Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);clock=new ManualClock(now);
        jdbc.update("UPDATE auth_authorization_policy SET role_only_mode=1");
        jdbc.update("""
            INSERT INTO auth_org_unit(id,org_code,org_name,org_type,parent_id,store_business_id,revision)
            VALUES(100,'C','公司','COMPANY',NULL,NULL,1),(101,'A','甲店','STORE',100,501,4),
                (102,'B','乙店','STORE',100,502,7),(200,'X','异公司','COMPANY',NULL,NULL,1),
                (201,'Y','异店','STORE',200,601,1)
            """);
        jdbc.update("""
            INSERT INTO auth_org_membership(id,user_id,org_id,is_primary,status,valid_from,valid_until)
            VALUES(71,1,101,1,'ACTIVE',?,NULL),(72,2,101,1,'ACTIVE',?,NULL),(73,3,101,1,'ACTIVE',?,NULL)
            """,Timestamp.from(now.minusSeconds(100)),Timestamp.from(now.minusSeconds(100)),Timestamp.from(now.minusSeconds(100)));
        jdbc.update("INSERT INTO auth_user_business_identity(user_id,identity_type,identity_id) VALUES(1,'BROKER',901)");
        jdbc.update("INSERT INTO auth_user_store_identity(user_id,store_id) VALUES(1,501),(2,501)");
        jdbc.update("INSERT INTO auth_role(id,role_code,role_name) VALUES(51,'BROKER','经纪'),(52,'MANAGER','经理')");
        for(var p:List.of(READ_OWN,REQUEST_OWN,READ_STORE,REVIEW_STORE)){
            jdbc.update("INSERT INTO auth_permission(permission_code,domain,operation,active,version) VALUES(?,'listing',?,1,1)",p,p);
            jdbc.update("INSERT INTO auth_role_permission(role_id,permission_code) VALUES(?,?)",
                    p.equals(READ_OWN)||p.equals(REQUEST_OWN)?51:52,p);
        }
        jdbc.update("INSERT INTO auth_user_role(user_id,role_id,active) VALUES(1,51,1),(2,52,1)");
        var gen=KeyPairGenerator.getInstance("Ed25519");issuer=gen.generateKeyPair();listing=gen.generateKeyPair();
        var prop=new AuthTokenProperties();prop.setSecret("isolated-rate-admission-test-secret");
        var tokens=new AuthTokenService(prop,new InMemoryTokenRevocationStore());tokens.initialize();
        var config=new AuthAuthorizationProperties(){@Override public java.security.PrivateKey signingKey(){return issuer.getPrivate();}};
        config.setResponseKeyId(AUTH);config.setResponsePublicKey(ServiceIdentityCrypto.encodePublicKey(issuer.getPublic()));
        trusted=new AuthAuthorizationProperties.TrustedCaller();trusted.setService(CALLER);
        trusted.setPublicKey(ServiceIdentityCrypto.encodePublicKey(listing.getPublic()));trusted.setAudiences(Set.of(CALLER));
        trusted.setOperations(Set.of(RPC.name()));trusted.setPermissionCodes(allAcl());
        config.setTrustedCallers(Map.of(LISTING,trusted));
        provider=new AuthAuthorizationRpcServiceImpl(tokens,repository,config,clock);
    }

    private static Set<String> allAcl(){return Set.of(READ_OWN,REQUEST_OWN,READ_STORE,REVIEW_STORE,READ_SUPERVISOR,REVIEW_SUPERVISOR,
            ListingSingleSigningSubmissionDayStoreReceipt.OPERATION,ListingCollaborationRegistrationDayStoreReceipt.OPERATION);}
    private Target target(Mode mode,String side,boolean existing){
        return new Target(mode,123,"DRAFT",source,9,side,existing?proposal:null,existing?2:0,existing?"a".repeat(64):null,1,901,100);
    }
    private String path(Target t){
        String base="/listings/"+t.listingId()+"/signing/fee-rates/"+t.sourceKind()+"/"+t.sourceId();
        return switch(t.mode()){
            case READ_OWN -> base+"/v1";
            case REQUEST_OWN -> base+"/"+t.feeSide()+"/request/v1";
            case READ_STORE -> "/listings/commission-rate-reviews/"+t.proposalId()+"/v1";
            case REVIEW_STORE -> "/listings/commission-rate-reviews/"+t.proposalId()+"/review/v1";
            case READ_SUPERVISOR -> "/listings/commission-rate-reviews/"+t.proposalId()+"/supervisor/v1";
            case REVIEW_SUPERVISOR -> "/listings/commission-rate-reviews/"+t.proposalId()+"/supervisor-review/v1";
            case FREEZE_CHECK -> "/listings/"+t.listingId()+"/signing/"+("DRAFT".equals(t.sourceKind())?
                    "drafts/"+t.sourceId()+"/submit":"collaborations/"+t.sourceId()+"/registration");
        };
    }
    private Bound bound(long actor,Target target){
        return bound(actor,target,path(target),List.of());
    }
    private Bound bound(long actor,Target target,String path,List<RequestBinding.QueryParameter> query){
        var current=repository.snapshot(actor,clock.instant()).orElseThrow();
        long at=clock.instant().getEpochSecond();
        String method=target.mode()==Mode.REQUEST_OWN||target.mode()==Mode.REVIEW_STORE||target.mode()==Mode.REVIEW_SUPERVISOR
                ||target.mode()==Mode.FREEZE_CHECK?"POST":"GET";
        String body=AuthzCanonicalHash.bodyHash("POST".equals(method)?"{\"synthetic\":true}".getBytes(java.nio.charset.StandardCharsets.UTF_8):new byte[0]);
        String credential=AuthzCanonicalHash.credentialDigest("isolated-revision-request");
        var original=new RequestBinding("gateway",CALLER,method,path,path,query,UUID.randomUUID().toString(),null,null,body,"b".repeat(64),nonce(),at,at+30);
        var snap=AuthzSignature.sign(new AuthorizationSnapshot(Long.toString(actor),current.permissionRevision(),current.catalogVersion(),
                current.businessAdmin(),current.permissions(),null,current.businessIdentities(),AuthzContract.ALGORITHM,AUTH,null),issuer.getPrivate());
        var digest=AuthzCanonicalHash.snapshotHash(snap);
        var context=AuthzSignature.sign(new AuthorizationContext(Long.toString(actor),current.permissionRevision(),current.credentialEpoch(),digest,
                AuthzOperationPolicy.contextOperations(current.permissions()),CALLER,original.requestId(),null,null,original.policyDigest(),
                AuthzCanonicalHash.resolveRequestHashFromDigest(credential,original),original.nonce(),at,at+30,at+30,
                current.businessIdentities(),AuthzContract.ALGORITHM,AUTH,null),issuer.getPrivate());
        var fresh=AuthzSignature.sign(new AuthzFreshness(Long.toString(actor),current.permissionRevision(),current.credentialEpoch(),AuthorizationStatus.ACTIVE,
                digest,at,at+25,original.nonce(),AuthzContract.ALGORITHM,AUTH,null),issuer.getPrivate());
        var ingress=new AuthzResponse(snap,context,fresh);
        return new Bound(original,credential,ingress,proof(target,ingress,original,RPC));
    }
    private CallerProof proof(Target target,AuthzResponse ingress,RequestBinding original,AuthzRpcOperation rpc){
        long at=clock.instant().getEpochSecond();
        return AuthzSignature.sign(new CallerProof(CALLER,"auth-service",rpc,UUID.randomUUID().toString(),
                callerHash(target,ingress,original),nonce(),at,at+5,AuthzContract.ALGORITHM,LISTING,null),listing.getPrivate());
    }
    private Bound rebind(Target target,Bound bound){
        return new Bound(bound.original(),bound.credential(),bound.ingress(),proof(target,bound.ingress(),bound.original(),RPC));
    }
    private ListingCommissionRateStoreReceipt check(Target target,Bound b){
        return provider.checkListingCommissionRateStore(target,b.original(),b.credential(),b.ingress(),b.proof());
    }
    private void verify(ListingCommissionRateStoreReceipt receipt,Target target,Bound b){
        receipt.verify(target,b.ingress(),b.original(),b.credential(),b.proof(),Map.of(AUTH,issuer.getPublic()),clock.instant());
    }
    private static String nonce(){byte[] data=new byte[32];new SecureRandom().nextBytes(data);return Base64.getUrlEncoder().withoutPadding().encodeToString(data);}

    @Test void ownAndStoreScopeExactOriginalRequestAndSeparatePermissionProof(){
        var request=target(Mode.REQUEST_OWN,"BUYER",false);var requestBound=bound(1,request);
        var receipt=check(request,requestBound);verify(receipt,request,requestBound);
        assertEquals(1,receipt.actor());assertEquals(100,receipt.company());
        assertEquals(new ListingRegistrationDayStoreReceipt.Store(71,101,501,4),receipt.handlerStore());
        assertEquals(receipt.handlerStore(),receipt.operatorStore());assertEquals(5,receipt.expiresAt()-receipt.issuedAt());
        assertThrows(AuthzException.class,()->check(request,requestBound));
        var opposite=target(Mode.REQUEST_OWN,"SELLER",false);
        assertThrows(AuthzException.class,()->check(opposite,rebind(opposite,requestBound)));
        var wrongVersion=new Target(request.mode(),request.listingId(),request.sourceKind(),source,10,request.feeSide(),null,0,null,1,901,100);
        assertThrows(AuthzException.class,()->verify(receipt,wrongVersion,requestBound));
        var read=target(Mode.READ_OWN,"BUYER",false);var readBound=bound(1,read);verify(check(read,readBound),read,readBound);
        var review=target(Mode.REVIEW_STORE,"SELLER",true);var reviewBound=bound(2,review);
        var reviewed=check(review,reviewBound);verify(reviewed,review,reviewBound);
        assertEquals(new ListingRegistrationDayStoreReceipt.Store(72,101,501,4),reviewed.operatorStore());
        assertEquals(71,reviewed.handlerStore().membership());
        var detail=target(Mode.READ_STORE,"SELLER",true);var detailBound=bound(2,detail);
        verify(check(detail,detailBound),detail,detailBound);
        var queue=bound(2,detail,"/listings/commission-rate-reviews/store/v1",List.of(new RequestBinding.QueryParameter("limit","20")));
        verify(check(detail,queue),detail,queue);
        assertThrows(AuthzException.class,()->check(detail,bound(2,detail,"/listings/commission-rate-reviews/store/v1",List.of(
                new RequestBinding.QueryParameter("limit","20"),new RequestBinding.QueryParameter("limit","10")))));
        assertThrows(AuthzException.class,()->check(detail,bound(2,detail,"/listings/commission-rate-reviews/store/v1",List.of(
                new RequestBinding.QueryParameter("companyId","100")))));
        assertThrows(AuthzException.class,()->check(review,bound(1,review)));
        assertThrows(AuthzException.class,()->check(request,bound(2,request)));
        assertThrows(AuthzException.class,()->check(review,bound(3,review)));
        // 同时拥有经理和本人权限、真实BROKER身份，也不能成为自己的费率审批人。
        jdbc.update("INSERT INTO auth_user_business_identity(user_id,identity_type,identity_id) VALUES(2,'BROKER',902)");
        var self=new Target(Mode.REVIEW_STORE,123,"DRAFT",source,9,"SELLER",proposal,2,"a".repeat(64),2,902,100);
        assertThrows(AuthzException.class,()->check(self,bound(2,self)));

        // 申请经纪自身获真实店级审核权限后，另一同店人员也不得代替其直属上级作审批。
        jdbc.update("INSERT INTO auth_user_role(user_id,role_id,active) VALUES(1,52,1)");
        assertThrows(AuthzException.class,()->check(review,rebind(review,reviewBound)));
        var readSpecial=bound(2,detail);verify(check(detail,readSpecial),detail,readSpecial);
        jdbc.update("DELETE FROM auth_user_role WHERE user_id=1 AND role_id=52");
        var wrongHash=new Target(review.mode(),123,"DRAFT",source,9,"SELLER",proposal,2,"c".repeat(64),1,901,100);
        assertThrows(AuthzException.class,()->verify(reviewed,wrongHash,reviewBound));
        var wrongProposal=new Target(review.mode(),123,"DRAFT",source,9,"SELLER",UUID.randomUUID().toString(),2,"a".repeat(64),1,901,100);
        assertThrows(AuthzException.class,()->check(wrongProposal,rebind(wrongProposal,reviewBound)));
        var wrongBroker=new Target(review.mode(),123,"DRAFT",source,9,"SELLER",proposal,2,"a".repeat(64),1,999,100);
        assertThrows(AuthzException.class,()->check(wrongBroker,rebind(wrongBroker,reviewBound)));
        var wrongCompany=new Target(review.mode(),123,"DRAFT",source,9,"SELLER",proposal,2,"a".repeat(64),1,901,200);
        assertThrows(AuthzException.class,()->check(wrongCompany,rebind(wrongCompany,reviewBound)));
        var borrowed=new Bound(reviewBound.original(),reviewBound.credential(),reviewBound.ingress(),
                proof(review,reviewBound.ingress(),reviewBound.original(),AuthzRpcOperation.CHECK_LISTING_COMMISSION_ISSUE_REVIEW_STORE));
        assertThrows(AuthzException.class,()->check(review,borrowed));
        trusted.setPermissionCodes(Set.of("listing.commission.issue.review.store"));
        assertThrows(AuthzException.class,()->check(review,rebind(review,reviewBound)));
        trusted.setPermissionCodes(allAcl());
        clock.set(now.plusSeconds(5));
        assertEquals(AuthzErrorCode.EXPIRED,assertThrows(AuthzException.class,()->verify(reviewed,review,reviewBound)).code());
        System.out.println("SALES34_RATE_REAL_SIGNED_OWN_STORE_EXACT_SIDE_SOURCE_ROLE_AND_EXPIRY_OK");
    }

    @Test void actualCurrentStoreAndGrantAreRecheckedNotHistoricalOrAdministrator(){
        var review=target(Mode.REVIEW_STORE,"BUYER",true);var previous=bound(2,review);
        jdbc.update("UPDATE auth_user_role SET valid_until=? WHERE user_id=2 AND role_id=52",Timestamp.from(now.plusSeconds(2)));
        var bounded=check(review,rebind(review,previous));assertEquals(now.plusSeconds(2).getEpochSecond(),bounded.expiresAt());
        jdbc.update("UPDATE auth_user_role SET valid_until=NULL WHERE user_id=2 AND role_id=52");
        jdbc.update("UPDATE user_account SET business_admin=1 WHERE id=2");
        jdbc.update("UPDATE auth_user_role SET active=0 WHERE user_id=2 AND role_id=52");
        assertThrows(AuthzException.class,()->check(review,rebind(review,previous)));
        jdbc.update("UPDATE auth_user_role SET active=1 WHERE user_id=2 AND role_id=52");
        // 原始签名公司店相同也不能使用旧当前店：经纪实际调店后只认新的实时门店。
        jdbc.update("UPDATE auth_org_membership SET status='ENDED',valid_until=? WHERE id=71",Timestamp.from(now));
        jdbc.update("INSERT INTO auth_org_membership(id,user_id,org_id,is_primary,status,valid_from) VALUES(74,1,102,1,'ACTIVE',?)",Timestamp.from(now));
        jdbc.update("UPDATE auth_user_store_identity SET store_id=502 WHERE user_id=1");
        assertThrows(AuthzException.class,()->check(review,rebind(review,previous)));
        jdbc.update("UPDATE auth_org_membership SET status='ENDED',valid_until=? WHERE id=72",Timestamp.from(now));
        jdbc.update("INSERT INTO auth_org_membership(id,user_id,org_id,is_primary,status,valid_from) VALUES(75,2,102,1,'ACTIVE',?)",Timestamp.from(now));
        jdbc.update("UPDATE auth_user_store_identity SET store_id=502 WHERE user_id=2");
        assertThrows(AuthzException.class,()->check(review,rebind(review,previous))); // 旧操作人票仍无效。
        var newer=bound(2,review);var receipt=check(review,newer);verify(receipt,review,newer);
        assertEquals(new ListingRegistrationDayStoreReceipt.Store(74,102,502,7),receipt.handlerStore());
        assertEquals(new ListingRegistrationDayStoreReceipt.Store(75,102,502,7),receipt.operatorStore());
        // 真实成员边界会退役旧镜像，显式注入实际冲突行而非更新一个已退役的不存在行。
        jdbc.update("INSERT INTO auth_user_store_identity(user_id,store_id) VALUES(1,501) ON DUPLICATE KEY UPDATE store_id=501");
        assertEquals(501L,jdbc.queryForObject("SELECT store_id FROM auth_user_store_identity WHERE user_id=1",Long.class));
        assertThrows(AuthzException.class,()->check(review,rebind(review,newer)));
        jdbc.update("UPDATE auth_user_store_identity SET store_id=502 WHERE user_id=1");
        jdbc.update("INSERT INTO auth_org_membership(id,user_id,org_id,is_primary,status,valid_from) VALUES(76,1,101,0,'ACTIVE',?)",
                Timestamp.from(now));
        assertThrows(AuthzException.class,()->check(review,rebind(review,newer)));
        jdbc.update("DELETE FROM auth_org_membership WHERE id=76");
        jdbc.update("INSERT INTO auth_org_membership(id,user_id,org_id,is_primary,status,valid_from) VALUES(77,1,101,0,'ACTIVE',?)",
                Timestamp.from(now.plusSeconds(2)));
        var shorter=check(review,rebind(review,newer));assertEquals(now.plusSeconds(2).getEpochSecond(),shorter.expiresAt());
        jdbc.update("UPDATE auth_org_unit SET status='DISABLED' WHERE id=100");
        assertThrows(AuthzException.class,()->check(review,rebind(review,newer)));
        System.out.println("SALES34_RATE_REAL_CURRENT_STORE_MOVE_MAPPING_AMBIGUITY_REVOKE_DEADLINE_OK");
    }

    private void grantFixture(String code,long role,long user){
        if(jdbc.queryForObject("SELECT COUNT(*) FROM auth_permission WHERE permission_code=?",Integer.class,code)==0)
            jdbc.update("INSERT INTO auth_permission(permission_code,domain,operation,active,version) VALUES(?,'listing',?,1,1)",code,code);
        if(jdbc.queryForObject("SELECT COUNT(*) FROM auth_role_permission WHERE role_id=? AND permission_code=?",Integer.class,role,code)==0)
            jdbc.update("INSERT INTO auth_role_permission(role_id,permission_code) VALUES(?,?)",role,code);
        if(jdbc.queryForObject("SELECT COUNT(*) FROM auth_user_role WHERE user_id=? AND role_id=?",Integer.class,user,role)==0)
            jdbc.update("INSERT INTO auth_user_role(user_id,role_id,active) VALUES(?,?,1)",user,role);
    }
    private void user(long id){
        jdbc.update("INSERT INTO user_account(id,username,password_hash,display_name,role_code,tenant_code,business_admin) VALUES(?,?, 'not-a-credential','test','UNKNOWN','test',0)",id,"rate"+id);
        jdbc.update("INSERT INTO auth_user_authorization_state(user_id,status) VALUES(?,'ACTIVE')",id);
    }
    private String activeRelation(long revision,long validUntil){
        String id=UUID.randomUUID().toString();
        String prior=revision==1?null:jdbc.queryForObject("SELECT relation_id FROM auth_listing_commission_rate_supervisor WHERE manager_user_id=1 AND relation_version=?",
                String.class,revision-1);
        String cfg=UUID.randomUUID().toString(),review=UUID.randomUUID().toString();
        jdbc.update("""
            INSERT INTO auth_authorization_audit(audit_id,actor_id,actor_revision,action,target_type,target_id,event_id,created_at)
            VALUES(?,4,1,'RATE_SUPERVISOR_CONFIGURED','USER',1,?,?),(?,5,1,'RATE_SUPERVISOR_REVIEW_APPROVED','USER',1,?,?)
            """,UUID.randomUUID().toString(),cfg,Timestamp.from(now.minusSeconds(3)),UUID.randomUUID().toString(),review,Timestamp.from(now.minusSeconds(2)));
        jdbc.update("""
            INSERT INTO auth_listing_commission_rate_supervisor(relation_id,relation_version,company_id,manager_user_id,
                store_org_id,store_business_id,store_membership_id,store_mapping_version,supervisor_user_id,status,
                valid_from_ms,valid_until_ms,operation_kind,prior_relation_id,prior_relation_version,configured_by,reviewed_by,
                created_ms,reviewed_ms,proposal_hash,request_id,review_request_id,review_reason,config_permission_revision,
                review_permission_revision,config_event_id,review_event_id,command_hash,reason,review_command_hash,review_approved)
            VALUES(?,?,100,1,101,501,71,4,3,'ACTIVE',?,?,'ASSIGN',?,?,4,5,?,?,?,?,?,'fixture approval',1,1,
                 ?,?,?, 'fixture config',?,TRUE)
            """,id,revision,now.minusSeconds(1).toEpochMilli(),validUntil,prior,revision-1,now.minusSeconds(3).toEpochMilli(),
                 now.minusSeconds(2).toEpochMilli(),"d".repeat(64),UUID.randomUUID().toString(),UUID.randomUUID().toString(),
                 cfg,review,"e".repeat(64),"f".repeat(64));
        return id;
    }
    private Target freeze(Approval approval){
        return new Target(Mode.FREEZE_CHECK,123,"DRAFT",source,9,"BUYER",proposal,2,"a".repeat(64),1,901,100,approval);
    }
    @Test void supervisorExactRelationshipAndFrozenApprovalRecheckedAfterRevokeReassignAndSourceLoss(){
        grantFixture(ListingSingleSigningSubmissionDayStoreReceipt.OPERATION,51,1);
        var regular=freeze(new Approval(ApprovalScope.STORE,2,null,null));
        var regularBound=bound(1,regular);verify(check(regular,regularBound),regular,regularBound);
        var ordinary=target(Mode.READ_STORE,"BUYER",true);var ordinaryRead=bound(2,ordinary);
        assertTrue(check(ordinary,ordinaryRead).reviewEligible());

        // 同一申请侧现在同时具有本店审核权限，普通店审核和旧批准冻结均须停止。
        jdbc.update("INSERT INTO auth_user_role(user_id,role_id,active) VALUES(1,52,1)");
        var review=target(Mode.REVIEW_STORE,"BUYER",true);
        assertThrows(AuthzException.class,()->check(review,bound(2,review)));
        assertFalse(check(ordinary,bound(2,ordinary)).reviewEligible());
        assertThrows(AuthzException.class,()->check(regular,bound(1,regular)));
        user(4);user(5);
        jdbc.update("INSERT INTO auth_org_unit(id,org_code,org_name,org_type,parent_id,revision) VALUES(105,'D','职能部门','DEPARTMENT',100,2)");
        jdbc.update("UPDATE auth_org_membership SET status='ENDED',valid_until=? WHERE id=73",Timestamp.from(now));
        jdbc.update("INSERT INTO auth_org_membership(id,user_id,org_id,is_primary,status,valid_from) VALUES(78,3,105,1,'ACTIVE',?)",Timestamp.from(now));
        jdbc.update("INSERT INTO auth_role(id,role_code,role_name) VALUES(54,'FIXTURE_UPPER','合成主管权限')");
        grantFixture(READ_SUPERVISOR,54,3);grantFixture(REVIEW_SUPERVISOR,54,3);
        var supervisorRead=target(Mode.READ_SUPERVISOR,"BUYER",true);
        var supervisorReview=target(Mode.REVIEW_SUPERVISOR,"BUYER",true);
        assertThrows(AuthzException.class,()->check(supervisorReview,bound(3,supervisorReview)));
        String relation=activeRelation(1,now.plusSeconds(60).toEpochMilli());
        var sb=bound(3,supervisorReview);var sr=check(supervisorReview,sb);verify(sr,supervisorReview,sb);
        assertTrue(sr.reviewEligible());assertNull(sr.operatorStore());
        assertEquals(relation,sr.supervisor().relationId());assertEquals(1,sr.supervisor().relationVersion());
        assertEquals(78,sr.supervisor().supervisorMembership());assertEquals("DEPARTMENT",sr.supervisor().supervisorOrgType());
        String audit=jdbc.queryForObject("SELECT review_event_id FROM auth_listing_commission_rate_supervisor WHERE relation_id=?",String.class,relation);
        jdbc.update("UPDATE auth_authorization_audit SET action='RATE_SUPERVISOR_REVIEW_REJECTED' WHERE event_id=?",audit);
        assertThrows(AuthzException.class,()->check(supervisorReview,bound(3,supervisorReview)));
        jdbc.update("UPDATE auth_authorization_audit SET action='RATE_SUPERVISOR_REVIEW_APPROVED' WHERE event_id=?",audit);

        var sRead=bound(3,supervisorRead,"/listings/commission-rate-reviews/supervisor/v1",List.of(new RequestBinding.QueryParameter("limit","20")));
        assertTrue(check(supervisorRead,sRead).reviewEligible());
        assertThrows(AuthzException.class,()->check(supervisorReview,bound(2,supervisorReview)));
        var approved=freeze(new Approval(ApprovalScope.SUPERVISOR,3,relation,1L));
        var frozenBound=bound(1,approved);var frozen=check(approved,frozenBound);verify(frozen,approved,frozenBound);
        assertEquals(relation,frozen.supervisor().relationId());assertEquals(71,frozen.handlerStore().membership());
        assertEquals(71,frozen.operatorStore().membership()); // 原签约提交人非主管，仍核当前经纪真实身份。
        var incorrect=freeze(new Approval(ApprovalScope.SUPERVISOR,3,relation,2L));
        assertThrows(AuthzException.class,()->check(incorrect,bound(1,incorrect)));
        assertThrows(AuthzException.class,()->check(approved,bound(1,approved,"/listings/123/signing/fee-rates/DRAFT/"+source+"/v1",List.of())));
        // 关系本身也能认定主管专属路径；临时撤角色不让同店另一经理代审批。
        jdbc.update("DELETE FROM auth_user_role WHERE user_id=1 AND role_id=52");
        assertFalse(check(ordinary,bound(2,ordinary)).reviewEligible());
        assertThrows(AuthzException.class,()->check(review,bound(2,review)));
        jdbc.update("INSERT INTO auth_user_role(user_id,role_id,active) VALUES(1,52,1)");
        jdbc.update("UPDATE auth_listing_commission_rate_supervisor SET status='REVOKED' WHERE relation_id=?",relation);
        assertThrows(AuthzException.class,()->check(approved,bound(1,approved)));
        assertThrows(AuthzException.class,()->check(supervisorReview,bound(3,supervisorReview)));
        String newer=activeRelation(2,now.plusSeconds(3).toEpochMilli());
        assertThrows(AuthzException.class,()->check(approved,bound(1,approved)));
        var newApproval=freeze(new Approval(ApprovalScope.SUPERVISOR,3,newer,2L));
        var recheck=check(newApproval,bound(1,newApproval));assertEquals(now.plusSeconds(3).getEpochSecond(),recheck.expiresAt());
        jdbc.update("DELETE FROM auth_role_permission WHERE role_id=54 AND permission_code=?",REVIEW_SUPERVISOR);
        assertThrows(AuthzException.class,()->check(newApproval,bound(1,newApproval)));
        assertFalse(check(supervisorRead,bound(3,supervisorRead)).reviewEligible());
        assertThrows(AuthzException.class,()->check(supervisorReview,bound(3,supervisorReview)));
        grantFixture(REVIEW_SUPERVISOR,54,3);
        jdbc.update("UPDATE auth_org_membership SET status='ENDED',valid_until=? WHERE id=78",Timestamp.from(now));
        jdbc.update("INSERT INTO auth_org_membership(id,user_id,org_id,is_primary,status,valid_from) VALUES(79,3,201,1,'ACTIVE',?)",Timestamp.from(now));
        assertThrows(AuthzException.class,()->check(newApproval,bound(1,newApproval)));
        System.out.println("SALES34_RATE_REAL_SUPERVISOR_RELATION_APPROVED_ONLY_FREEZE_REVOKE_CHANGE_SOURCE_LOSS_OK");
    }
    @Test void legacyAdministratorNameStillCannotGrantRateOrSupervisorConfiguration(){
        jdbc.update("UPDATE auth_authorization_policy SET role_only_mode=0");
        var rights=List.of(READ_OWN,REQUEST_OWN,READ_STORE,REVIEW_STORE,READ_SUPERVISOR,REVIEW_SUPERVISOR,
                "auth.commission.rate.supervisor.configure","auth.commission.rate.supervisor.review");
        for(String code:rights){
            if(jdbc.queryForObject("SELECT COUNT(*) FROM auth_permission WHERE permission_code=?",Integer.class,code)==0)
                jdbc.update("INSERT INTO auth_permission(permission_code,domain,operation,active,version) VALUES(?,?,?,1,1)",
                        code,code.startsWith("auth.")?"auth":"listing",code);
        }
        assertTrue(repository.snapshot(3,now).orElseThrow().businessAdmin());
        assertTrue(java.util.Collections.disjoint(repository.snapshot(3,now).orElseThrow().permissions(),rights));
        System.out.println("SALES34_RATE_LEGACY_ADMIN_NO_IMPLICIT_NEW_RATE_OR_CONFIG_GRANTS_OK");
    }
}
