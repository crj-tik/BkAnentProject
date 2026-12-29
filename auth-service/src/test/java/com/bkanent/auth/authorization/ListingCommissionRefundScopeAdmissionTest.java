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
import java.security.*;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import static com.bkanent.common.authz.ListingCommissionRefundScopeReceipt.*;
import static org.junit.jupiter.api.Assertions.*;

/** 真实Auth provider、独立签名和持久公司/当前主店/BROKER目录，合成业务目标由受信Listing模拟调用。 */
class ListingCommissionRefundScopeAdmissionTest {
    JdbcTemplate jdbc;AuthorizationRepository repository;AuthAuthorizationRpcServiceImpl provider;
    AuthAuthorizationProperties.TrustedCaller trusted;KeyPair issuer,listing;ManualClock clock;Instant now;
    static final String AUTH="refund-authority-test",KEY="refund-listing-test";
    final String commission=UUID.randomUUID().toString(),request=UUID.randomUUID().toString(),actual=UUID.randomUUID().toString();
    private static final class ManualClock extends Clock{
        Instant now;ManualClock(Instant i){now=i;}public Instant instant(){return now;}public ZoneId getZone(){return ZoneOffset.UTC;}
        public Clock withZone(ZoneId z){return Clock.fixed(now,z);}
    }
    record Bound(RequestBinding original,String credential,AuthzResponse ingress,CallerProof proof){}
    @BeforeEach void setup()throws Exception{
        var f=new AuthorizationRepositoryTest();f.setup();jdbc=f.jdbc;
        repository=new AuthorizationRepository(jdbc,new DataSourceTransactionManager(jdbc.getDataSource()),true);
        var ddl=java.nio.file.Files.readString(java.nio.file.Path.of("../sql/migrations/20261228_auth_commission_rate_supervisor.sql"));
        var tables=java.util.regex.Pattern.compile("CREATE TABLE IF NOT EXISTS [\\s\\S]+?;",java.util.regex.Pattern.CASE_INSENSITIVE).matcher(ddl);
        int tableCount=0;while(tables.find()){
            jdbc.execute(tables.group().replaceAll("CHARACTER SET ascii COLLATE ascii_bin","")
                    .replaceAll("ON UPDATE CURRENT_TIMESTAMP(?:\\(6\\))?","").replaceAll("ENGINE=InnoDB[^;]*",""));tableCount++;
        }assertTrue(tableCount>0);
        now=Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);clock=new ManualClock(now);
        jdbc.update("UPDATE auth_authorization_policy SET role_only_mode=1");
        jdbc.update("""
            INSERT INTO auth_org_unit(id,org_code,org_name,org_type,parent_id,store_business_id,revision)
            VALUES(100,'C','公司','COMPANY',NULL,NULL,1),(101,'A','甲店','STORE',100,501,4),
                (102,'B','乙店','STORE',100,502,7),(105,'D','职能','DEPARTMENT',100,NULL,3)
            """);
        jdbc.update("""
            INSERT INTO auth_org_membership(id,user_id,org_id,is_primary,status,valid_from,valid_until)
            VALUES(71,1,101,1,'ACTIVE',?,NULL),(72,2,101,1,'ACTIVE',?,NULL),(73,3,105,1,'ACTIVE',?,NULL)
            """,Timestamp.from(now.minusSeconds(100)),Timestamp.from(now.minusSeconds(100)),Timestamp.from(now.minusSeconds(100)));
        jdbc.update("INSERT INTO auth_user_business_identity(user_id,identity_type,identity_id) VALUES(1,'BROKER',901),(2,'BROKER',902)");
        jdbc.update("INSERT INTO auth_role(id,role_code,role_name) VALUES(51,'BROKER','经纪'),(52,'MANAGER','经理'),(53,'UPPER','主管合成角色')");
        for(String p:List.of(READ_OWN,REQUEST_OWN,REGISTER_OWN,READ_STORE,REVIEW_STORE,ListingCommissionRateStoreReceipt.REVIEW_STORE,
                ListingCommissionReviewStoreReceipt.OPERATION)){
            jdbc.update("INSERT INTO auth_permission(permission_code,domain,operation,active,version) VALUES(?,'listing',?,1,1)",p,p);
        }
        for(String p:List.of(READ_OWN,REQUEST_OWN,REGISTER_OWN))jdbc.update("INSERT INTO auth_role_permission(role_id,permission_code) VALUES(51,?)",p);
        for(String p:List.of(READ_STORE,REVIEW_STORE))jdbc.update("INSERT INTO auth_role_permission(role_id,permission_code) VALUES(52,?)",p);
        jdbc.update("INSERT INTO auth_user_role(user_id,role_id,active) VALUES(1,51,1),(2,52,1),(3,53,1)");
        var gen=KeyPairGenerator.getInstance("Ed25519");issuer=gen.generateKeyPair();listing=gen.generateKeyPair();
        var tp=new AuthTokenProperties();tp.setSecret("isolated-refund-admission-test-secret");
        var tokens=new AuthTokenService(tp,new InMemoryTokenRevocationStore());tokens.initialize();
        var config=new AuthAuthorizationProperties(){@Override public PrivateKey signingKey(){return issuer.getPrivate();}};
        config.setResponseKeyId(AUTH);config.setResponsePublicKey(ServiceIdentityCrypto.encodePublicKey(issuer.getPublic()));
        trusted=new AuthAuthorizationProperties.TrustedCaller();trusted.setService(CALLER);trusted.setPublicKey(ServiceIdentityCrypto.encodePublicKey(listing.getPublic()));
        trusted.setAudiences(Set.of(CALLER));trusted.setOperations(Set.of(RPC.name()));
        trusted.setPermissionCodes(Set.of(READ_OWN,REQUEST_OWN,REGISTER_OWN,READ_STORE,REVIEW_STORE));
        config.setTrustedCallers(Map.of(KEY,trusted));provider=new AuthAuthorizationRpcServiceImpl(tokens,repository,config,clock);
    }
    Target target(Mode mode,boolean existing,boolean refund){
        return new Target(mode,123,commission,2,"a".repeat(64),100,"BUYER",1,901,existing?request:null,
                existing?refund?3:1:0,existing?"b".repeat(64):null,refund?actual:null,refund?"c".repeat(64):null);
    }
    String path(Target t){
        String side="/listings/commissions/"+t.commissionId()+"/refunds";
        String base="/listings/commission-refunds/"+t.refundRequestId();
        return switch(t.mode()){
            case READ_OWN -> t.refundRequestId()==null?side+"/v1":base+"/v1";
            case REQUEST_OWN -> side+"/requests/v1";
            case REGISTER_OWN -> base+"/actual/v1";
            case READ_STORE -> base+"/store/v1";
            case REVIEW_STORE -> base+"/decision/v1";
        };
    }
    Bound bound(long actor,Target target){return bound(actor,target,path(target),List.of());}
    Bound bound(long actor,Target target,String path,List<RequestBinding.QueryParameter> query){
        var current=repository.snapshot(actor,clock.instant()).orElseThrow();long at=clock.instant().getEpochSecond();
        String method=target.mode()==Mode.READ_OWN||target.mode()==Mode.READ_STORE?"GET":"POST";
        String body=AuthzCanonicalHash.bodyHash(("POST".equals(method)?"{\"synthetic\":true}":"").getBytes(java.nio.charset.StandardCharsets.UTF_8));
        String credential=AuthzCanonicalHash.credentialDigest("synthetic-refund-authorized");
        var original=new RequestBinding("gateway",CALLER,method,path,path,query,UUID.randomUUID().toString(),null,null,body,"d".repeat(64),nonce(),at,at+30);
        var snap=AuthzSignature.sign(new AuthorizationSnapshot(Long.toString(actor),current.permissionRevision(),current.catalogVersion(),
                current.businessAdmin(),current.permissions(),null,current.businessIdentities(),AuthzContract.ALGORITHM,AUTH,null),issuer.getPrivate());
        String digest=AuthzCanonicalHash.snapshotHash(snap);
        var c=AuthzSignature.sign(new AuthorizationContext(Long.toString(actor),current.permissionRevision(),current.credentialEpoch(),digest,
                AuthzOperationPolicy.contextOperations(current.permissions()),CALLER,original.requestId(),null,null,original.policyDigest(),
                AuthzCanonicalHash.resolveRequestHashFromDigest(credential,original),original.nonce(),at,at+30,at+30,current.businessIdentities(),
                AuthzContract.ALGORITHM,AUTH,null),issuer.getPrivate());
        var fresh=AuthzSignature.sign(new AuthzFreshness(Long.toString(actor),current.permissionRevision(),current.credentialEpoch(),AuthorizationStatus.ACTIVE,
                digest,at,at+25,original.nonce(),AuthzContract.ALGORITHM,AUTH,null),issuer.getPrivate());
        var ingress=new AuthzResponse(snap,c,fresh);return new Bound(original,credential,ingress,proof(target,ingress,original,RPC));
    }
    CallerProof proof(Target target,AuthzResponse ingress,RequestBinding original,AuthzRpcOperation op){
        long at=clock.instant().getEpochSecond();
        return AuthzSignature.sign(new CallerProof(CALLER,"auth-service",op,UUID.randomUUID().toString(),callerHash(target,ingress,original),
                nonce(),at,at+5,AuthzContract.ALGORITHM,KEY,null),listing.getPrivate());
    }
    Bound rebind(Target t,Bound b){return new Bound(b.original(),b.credential(),b.ingress(),proof(t,b.ingress(),b.original(),RPC));}
    ListingCommissionRefundScopeReceipt check(Target t,Bound b){
        return provider.checkListingCommissionRefundScope(t,b.original(),b.credential(),b.ingress(),b.proof());
    }
    void verify(ListingCommissionRefundScopeReceipt receipt,Target t,Bound b){
        receipt.verify(t,b.ingress(),b.original(),b.credential(),b.proof(),Map.of(AUTH,issuer.getPublic()),clock.instant());
    }
    static String nonce(){byte[] d=new byte[32];new SecureRandom().nextBytes(d);return Base64.getUrlEncoder().withoutPadding().encodeToString(d);}

    @Test void exactIndependentOwnReadRequestRegisterManagerApproveAndOriginalReceipt(){
        var ask=target(Mode.REQUEST_OWN,false,false);var ab=bound(1,ask);var ar=check(ask,ab);verify(ar,ask,ab);
        assertEquals(new ListingRegistrationDayStoreReceipt.Store(71,101,501,4),ar.handlerStore());assertFalse(ar.reviewEligible());
        assertThrows(AuthzException.class,()->check(ask,ab));
        var before=target(Mode.READ_OWN,false,false);var beforeBound=bound(1,before);verify(check(before,beforeBound),before,beforeBound);
        var after=target(Mode.READ_OWN,true,false);
        var mine=bound(1,after,"/listings/commission-refunds/mine/v1",List.of(new RequestBinding.QueryParameter("limit","20")));
        verify(check(after,mine),after,mine);
        var read=target(Mode.READ_STORE,true,false);var rb=bound(2,read);var readProof=check(read,rb);verify(readProof,read,rb);
        assertTrue(readProof.reviewEligible());
        var queue=bound(2,read,"/listings/commission-refunds/store/v1",List.of(new RequestBinding.QueryParameter("limit","10")));
        verify(check(read,queue),read,queue);
        var review=target(Mode.REVIEW_STORE,true,false);var rv=bound(2,review);var rvr=check(review,rv);verify(rvr,review,rv);
        var register=target(Mode.REGISTER_OWN,true,false);var reg=bound(1,register);verify(check(register,reg),register,reg);
        assertEquals(72,rvr.operatorStore().membership());
        var finalRead=target(Mode.READ_OWN,true,true);var fb=bound(1,finalRead);var fr=check(finalRead,fb);verify(fr,finalRead,fb);
        var otherActual=new Target(finalRead.mode(),123,commission,2,"a".repeat(64),100,"BUYER",1,901,request,3,"b".repeat(64),
                UUID.randomUUID().toString(),"c".repeat(64));
        assertThrows(AuthzException.class,()->verify(fr,otherActual,fb));
        var otherVersion=new Target(review.mode(),123,commission,2,"a".repeat(64),100,"BUYER",1,901,request,2,"b".repeat(64),null,null);
        assertThrows(AuthzException.class,()->verify(rvr,otherVersion,rv));
        var wrongSource=new Target(review.mode(),123,commission,2,"a".repeat(64),100,"BUYER",1,901,UUID.randomUUID().toString(),1,"b".repeat(64),null,null);
        assertThrows(AuthzException.class,()->check(wrongSource,rebind(wrongSource,rv)));
        assertThrows(AuthzException.class,()->check(register,bound(2,register)));
        assertThrows(AuthzException.class,()->check(review,bound(1,review)));
        // 人工确认和主管审批路径不属于本期业务；即使复用有效退款票据也拒绝。
        var oldConfirmPath="/listings/commission-refunds/"+request+"/confirm/v1";
        assertThrows(AuthzException.class,()->check(review,bound(2,review,oldConfirmPath,List.of())));
        var oldSupervisorPath="/listings/commission-refunds/"+request+"/supervisor-decision/v1";
        assertThrows(AuthzException.class,()->check(review,bound(2,review,oldSupervisorPath,List.of())));
        var forged=new Bound(rv.original(),rv.credential(),rv.ingress(),proof(review,rv.ingress(),rv.original(),AuthzRpcOperation.CHECK_LISTING_COMMISSION_RATE_STORE));
        assertThrows(AuthzException.class,()->check(review,forged));
        trusted.setPermissionCodes(Set.of(ListingCommissionRateStoreReceipt.REVIEW_STORE,ListingCommissionReviewStoreReceipt.OPERATION));
        assertThrows(AuthzException.class,()->check(review,rebind(review,rv)));
        trusted.setPermissionCodes(Set.of(READ_OWN,REQUEST_OWN,REGISTER_OWN,READ_STORE,REVIEW_STORE));
        jdbc.update("DELETE FROM auth_role_permission WHERE role_id=52 AND permission_code=?",REVIEW_STORE);
        var currentRead=check(read,bound(2,read));assertFalse(currentRead.reviewEligible());
        assertThrows(AuthzException.class,()->check(review,rebind(review,rv)));
        clock.now=now.plusSeconds(5);
        assertEquals(AuthzErrorCode.EXPIRED,assertThrows(AuthzException.class,()->verify(fr,finalRead,fb)).code());
        System.out.println("SALES35_REFUND_INDEPENDENT_OWN_STORE_ACTIONS_EXACT_SIGNED_SCOPE_AND_REVOCATION_OK");
    }
    @Test void managerActualScopeNeverSelfApprovesOrInheritsFeePermission(){
        var review=target(Mode.REVIEW_STORE,true,false);var read=target(Mode.READ_STORE,true,false);var b=bound(2,review);
        jdbc.update("INSERT INTO auth_role_permission(role_id,permission_code) VALUES(51,?)",ListingCommissionRateStoreReceipt.REVIEW_STORE);
        assertThrows(AuthzException.class,()->check(review,rebind(review,b)));
        var p=check(read,bound(2,read));assertFalse(p.reviewEligible());
        jdbc.update("DELETE FROM auth_role_permission WHERE role_id=51 AND permission_code=?",ListingCommissionRateStoreReceipt.REVIEW_STORE);
        var self=new Target(Mode.REVIEW_STORE,123,commission,2,"a".repeat(64),100,"BUYER",2,902,request,1,"b".repeat(64),null,null);
        assertThrows(AuthzException.class,()->check(self,bound(2,self)));
        var unauthorized=new Target(Mode.REVIEW_STORE,123,commission,2,"a".repeat(64),100,"BUYER",1,999,request,1,"b".repeat(64),null,null);
        assertThrows(AuthzException.class,()->check(unauthorized,rebind(unauthorized,b)));
        // 申请侧已真实调店，之前签发的原店经理票不能变成当前店管理权。
        jdbc.update("UPDATE auth_org_membership SET status='ENDED',valid_until=? WHERE id=71",Timestamp.from(now));
        jdbc.update("INSERT INTO auth_org_membership(id,user_id,org_id,is_primary,status,valid_from) VALUES(74,1,102,1,'ACTIVE',?)",Timestamp.from(now));
        assertThrows(AuthzException.class,()->check(review,rebind(review,b)));
        jdbc.update("UPDATE auth_org_membership SET status='ENDED',valid_until=? WHERE id=72",Timestamp.from(now));
        jdbc.update("INSERT INTO auth_org_membership(id,user_id,org_id,is_primary,status,valid_from) VALUES(75,2,102,1,'ACTIVE',?)",Timestamp.from(now));
        assertThrows(AuthzException.class,()->check(review,rebind(review,b)));
        var newer=bound(2,review);var result=check(review,newer);verify(result,review,newer);
        assertEquals(102,result.handlerStore().organization());
        assertEquals(74,result.handlerStore().membership());
        System.out.println("SALES35_REFUND_REAL_CURRENT_STORE_NO_SELF_OR_OLD_FEE_AUTHORITY_OK");
    }
}
