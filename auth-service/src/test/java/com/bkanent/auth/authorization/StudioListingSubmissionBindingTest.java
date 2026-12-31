package com.bkanent.auth.authorization;

import com.bkanent.common.authz.*;
import com.bkanent.common.listing.StudioListingApplication;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static com.bkanent.common.listing.StudioListingApplication.*;
import static org.junit.jupiter.api.Assertions.*;

class StudioListingSubmissionBindingTest {
    private KeyPair authority, gateway, agent;
    private StudioListingAuthFixture f;
    private Map<String,java.security.PublicKey> keys;
    private final SecureRandom random = new SecureRandom();

    @BeforeEach void setup() throws Exception {
        var gen=KeyPairGenerator.getInstance("Ed25519");
        authority=gen.generateKeyPair(); gateway=gen.generateKeyPair(); agent=gen.generateKeyPair();
        f=new StudioListingAuthFixture(authority,"k-auth",gateway,"k-gateway",agent,"k-agent",123,41,900,1900,100,
                Set.of(OPERATION,"listing.read","customer.read"));
        keys=Map.of("k-auth",authority.getPublic());
    }
    private String nonce(){byte[] bytes=new byte[32];random.nextBytes(bytes);return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);}
    private String id(){return UUID.randomUUID().toString();}
    private AuthzResponse ingress(){return ingress(f.token());}
    private AuthzResponse ingress(String token){
        long now=Instant.now().getEpochSecond();
        var req=new RequestBinding("gateway",AGENT,"POST","/studio/v3/conversations/test/messages","/studio/v3/conversations/test/messages",
                List.of(),id(),null,null,"b".repeat(64),"c".repeat(64),nonce(),now,now+30);
        var proof=AuthzSignature.sign(new CallerProof("gateway","auth-service",AuthzRpcOperation.RESOLVE_REQUEST_AUTHORIZATION,
                req.requestId(),AuthzCanonicalHash.resolveRequestHash(token,req),req.nonce(),now,now+30,AuthzContract.ALGORITHM,"k-gateway",null),
                gateway.getPrivate());
        return f.provider.resolveRequestAuthorization(token,req,proof);
    }
    private ExecutionBinding execution(AuthzResponse entry,List<String> ops,String content,String run){
        long now=Instant.now().getEpochSecond();
        return new ExecutionBinding(AGENT,entry.context().actorId(),run,"session-1",ops,entry.context().requestHash(),
                content,entry.context().policyDigest(),id(),nonce(),now,now+25,AuthzContract.ALGORITHM);
    }
    private CallerProof proof(ExecutionBinding b,AuthzRpcOperation op,String h){
        return AuthzSignature.sign(new CallerProof(AGENT,"auth-service",op,b.requestId(),h,b.nonce(),b.issuedAtEpochSecond(),
                b.expiresAtEpochSecond(),AuthzContract.ALGORITHM,"k-agent",null),agent.getPrivate());
    }
    private Delegation parent(String run){
        var i=ingress();var e=execution(i,i.context().allowedOperations(),"d".repeat(64),run);
        return new Delegation(i,e,f.provider.bindExecution(i,e,proof(e,AuthzRpcOperation.BIND_EXECUTION,AuthzCanonicalHash.executionBindingRequestHash(i,e))));
    }
    private Command command(Delegation p,String request,String work,long listing,long version){
        return new Command(request,work,p.execution().runId(),listing,version,AuthzCanonicalHash.signedResponseHash(p.ingress()));
    }
    private ExecutionBinding child(Delegation p,Command c){return execution(p.ingress(),List.of(OPERATION),c.digest(),p.execution().runId());}
    private Delegation bind(Command c,Delegation p,ExecutionBinding b){
        var grant=f.provider.bindStudioListingSubmission(c,p,b,proof(b,BIND_RPC,submissionBindingHash(c,p,b)));
        return new Delegation(p.ingress(),b,grant.bound(),grant.issuerProof());
    }
    private int rows(String table){return f.jdbc.queryForObject("SELECT COUNT(*) FROM "+table,Integer.class);}
    private record Entry(Delegation parent,RequestBinding request,String digest){}
    private Entry entry(String run,String path){
        long n=Instant.now().getEpochSecond();String token=f.token();
        var request=new RequestBinding("gateway",AGENT,"POST",path,path,List.of(),id(),null,null,"b".repeat(64),"c".repeat(64),nonce(),n,n+30);
        var signed=AuthzSignature.sign(new CallerProof("gateway","auth-service",AuthzRpcOperation.RESOLVE_REQUEST_AUTHORIZATION,request.requestId(),
                AuthzCanonicalHash.resolveRequestHash(token,request),request.nonce(),n,n+30,AuthzContract.ALGORITHM,"k-gateway",null),gateway.getPrivate());
        var i=f.provider.resolveRequestAuthorization(token,request,signed);var b=execution(i,i.context().allowedOperations(),"d".repeat(64),run);
        return new Entry(new Delegation(i,b,f.provider.bindExecution(i,b,proof(b,AuthzRpcOperation.BIND_EXECUTION,AuthzCanonicalHash.executionBindingRequestHash(i,b)))),request,AuthzCanonicalHash.credentialDigest(token));
    }
    private void admit(Entry e,Command c,StudioScopedAction.ApprovalAnchor a){
        var b=child(e.parent,c);assertTrue(f.provider.admitStudioListingApproval(c,e.parent,b,e.request,e.digest,a,proof(b,StudioScopedAction.ADMIT_RPC,approvalBindingHash(c,e.parent,b,e.request,e.digest,a,null))));
    }
    private Delegation resume(Entry e,Command c,StudioScopedAction.ApprovalResume r){
        var b=child(e.parent,c);var g=f.provider.bindStudioListingApprovedSubmission(c,e.parent,b,e.request,e.digest,r,proof(b,StudioScopedAction.RESUME_RPC,approvalBindingHash(c,e.parent,b,e.request,e.digest,null,r)));
        return new Delegation(e.parent.ingress(),b,g.bound(),g.issuerProof());
    }
    @Test void listingExactApprovalAdmissionDoesNotSubmitAndFreshCallbackOnlySameOriginal()throws Exception{
        var e=entry("listing-risk","/agent/studio/v3/conversations/test/messages");var c=command(e.parent,"original-command","original-work",1234,8);
        var anchor=new StudioScopedAction.ApprovalAnchor("approval","e".repeat(64),1);
        assertEquals(anchor,wire(anchor,StudioScopedAction.ApprovalAnchor.class));
        admit(e,c,anchor);assertEquals(0,rows("auth_studio_listing_submission"));
        assertThrows(AuthzException.class,()->bind(c,e.parent,child(e.parent,c)));
        var cb=entry(c.runId(),"/agent/supervisor/approvals/callback");
        var cc=command(cb.parent,c.requestId(),c.workId(),c.listingId(),c.expectedVersion());
        var decision=new StudioScopedAction.ApprovalResume(anchor,"f".repeat(64),cb.parent.execution().executionHash());
        assertEquals(decision,wire(decision,StudioScopedAction.ApprovalResume.class));
        assertThrows(AuthzException.class,()->bind(cc,cb.parent,child(cb.parent,cc)));
        assertThrows(AuthzException.class,()->resume(cb,command(cb.parent,c.requestId(),c.workId(),c.listingId()+1,c.expectedVersion()),decision));
        assertThrows(AuthzException.class,()->resume(cb,command(cb.parent,c.requestId(),c.workId(),c.listingId(),c.expectedVersion()+1),decision));
        assertThrows(AuthzException.class,()->resume(cb,cc,new StudioScopedAction.ApprovalResume(new StudioScopedAction.ApprovalAnchor("other","e".repeat(64),1),decision.decisionHash(),decision.approvalExecutionHash())));
        assertEquals(0,rows("auth_studio_listing_submission"));resume(cb,cc,decision).verify(cc,keys,Instant.now());assertEquals(1,rows("auth_studio_listing_submission"));
        f.revokeSubmissionPermission();assertThrows(AuthzException.class,()->resume(cb,cc,decision));assertEquals(1,rows("auth_studio_listing_submission"));
    }
    @Test void boundedTypedProofRoundTripsAndFreshRetryKeepsOneFact(){
        var p=parent("run-1");var c=command(p,"r","work-1",1234,8);var b=child(p,c);
        var d=bind(c,p,b); d.verify(c,keys,Instant.now());
        assertEquals(List.of(OPERATION),d.bound().context().allowedOperations());
        assertTrue(d.deadline()<=p.deadline()); assertTrue(d.bound().context().expiresAtEpochSecond()<=p.deadline());
        assertEquals(AuthzErrorCode.REPLAY_DETECTED,assertThrows(AuthzException.class,()->bind(c,p,b)).code());
        var retry=bind(c,p,child(p,c)); retry.verify(c,keys,Instant.now());
        assertEquals(1,rows("auth_studio_listing_submission"));assertEquals(1,rows("auth_authorization_execution_binding"));
        // 旧的通用绑定接口不因派生子票而允许第二个执行元组。
        assertThrows(AuthzException.class,()->f.provider.bindExecution(p.ingress(),b,
                proof(b,AuthzRpcOperation.BIND_EXECUTION,AuthzCanonicalHash.executionBindingRequestHash(p.ingress(),b))));
    }
    @Test void requestParentAndIssuedGrantSurviveTheActualRpcSerializer() throws Exception {
        var p=parent("wire-parent"); var c=command(p,"wire-r","work-1",1234,8); var b=child(p,c);
        var input=wire(p,Delegation.class);
        var issued=f.provider.bindStudioListingSubmission(c,input,b,proof(b,BIND_RPC,submissionBindingHash(c,input,b)));
        var restored=wire(issued,SubmissionGrant.class);
        var d=wire(new Delegation(input.ingress(),b,restored.bound(),restored.issuerProof()),Delegation.class);
        d.verify(c,keys,Instant.now());
    }
    private static <T> T wire(T value,Class<T> type) throws Exception {
        var serialization=new com.bkanent.common.serialize.Fastjson2ConstructorSerialization();
        var bytes=new java.io.ByteArrayOutputStream(); var out=serialization.serialize(null,bytes);
        out.writeObject(value); out.flushBuffer();
        return serialization.deserialize(null,new java.io.ByteArrayInputStream(bytes.toByteArray())).readObject(type);
    }

    @Test void ownerRunAndWorkEachPermitOnlyTheOriginalCommand(){
        var p=parent("run-1");var c=command(p,"r","work-1",1234,8);bind(c,p,child(p,c));
        for(var changed:List.of(command(p,"r","work-1",1235,8), command(p,"r","work-1",1234,9), command(p,"r","work-2",1234,8))){
            assertEquals(AuthzErrorCode.CONTEXT_CONFLICT,assertThrows(AuthzException.class,()->bind(changed,p,child(p,changed))).code());
        }
        var p2=parent("run-2");var c2=command(p2,"r","work-1",1234,8);
        assertThrows(AuthzException.class,()->bind(c2,p2,child(p2,c2)));
        assertEquals(1,rows("auth_studio_listing_submission"));assertEquals(2,rows("auth_authorization_execution_binding"));
    }
    @Test void generalBoundResponseIsNotAPurposeReceiptAndParentMustExistInLedger(){
        var i=ingress();var c=new Command("r","work-a","run-a",42,0,AuthzCanonicalHash.signedResponseHash(i));
        var b=execution(i,List.of(OPERATION),c.digest(),c.runId());
        var general=new Delegation(i,b,f.provider.bindExecution(i,b,proof(b,AuthzRpcOperation.BIND_EXECUTION,AuthzCanonicalHash.executionBindingRequestHash(i,b))));
        assertThrows(AuthzException.class,()->general.verify(c,keys,Instant.now()));
        var p=parent("run-2"); var cc=command(p,"rr","work-b",42,1);
        f.jdbc.update("DELETE FROM auth_authorization_execution_binding WHERE ingress_request_hash=?",p.execution().ingressRequestHash());
        assertThrows(AuthzException.class,()->bind(cc,p,child(p,cc)));
        assertEquals(0,rows("auth_studio_listing_submission"));
    }
    @Test void optInCallerAclRoleAndCurrentStoreAreIndependentOfOrdinaryRun(){
        var p=parent("run-1");var c=command(p,"r","work-1",1234,8);
        f.properties.setStudioListingSubmissionEnabled(false);
        assertEquals(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE,assertThrows(AuthzException.class,()->bind(c,p,child(p,c))).code());
        f.properties.setStudioListingSubmissionEnabled(true);
        var caller=f.properties.getTrustedCallers().get("k-agent");
        var acl=Set.copyOf(caller.getOperations());caller.setOperations(Set.of("BIND_EXECUTION"));
        assertEquals(AuthzErrorCode.PERMISSION_DENIED,assertThrows(AuthzException.class,()->bind(c,p,child(p,c))).code());
        caller.setOperations(acl);
        f.jdbc.update("UPDATE auth_org_membership SET is_primary=0 WHERE user_id=123");
        assertThrows(AuthzException.class,()->bind(c,p,child(p,c)));
        f.jdbc.update("UPDATE auth_org_membership SET is_primary=1 WHERE user_id=123");
        f.revokeSubmissionPermission();
        assertThrows(AuthzException.class,()->bind(c,p,child(p,c)));
        assertFalse(ingress().context().allowedOperations().contains(OPERATION));
        assertEquals(0,rows("auth_studio_listing_submission"));
    }
    @Test void independentReviewerMayReadOwnWorkspaceButNeverDeriveBrokerSubmission() {
        var reviewer=ingress(f.addReviewer(456,Set.of("agent.workflow.read","listing.application.review")));
        assertEquals("456", reviewer.context().actorId());
        assertEquals(100L, reviewer.context().companyId());
        assertEquals(87L, reviewer.context().businessIdentities().get("DEPARTMENT"));
        assertNull(reviewer.context().orgStoreId());
        assertFalse(reviewer.context().businessIdentities().containsKey("BROKER"));
        assertEquals(List.of("agent.workflow.read","listing.application.review"), reviewer.context().allowedOperations());
        var c=new Command("review-r","work-a","audit-run",1234,8,AuthzCanonicalHash.signedResponseHash(reviewer));
        var rb=execution(reviewer,List.of(OPERATION),c.digest(),c.runId());
        assertThrows(AuthzException.class,()->f.provider.bindExecution(reviewer,rb,
                proof(rb,AuthzRpcOperation.BIND_EXECUTION,AuthzCanonicalHash.executionBindingRequestHash(reviewer,rb))));
        assertEquals(0,rows("auth_studio_listing_submission"));
    }
    @Test void purposeProofBindsExactCommandAndChildUnderAuthKey(){
        var p=parent("run-1");var c=command(p,"r","work-1",1234,8);var d=bind(c,p,child(p,c));
        assertThrows(AuthzException.class,()->d.verify(command(p,"r","work-1",1235,8),keys,Instant.now()));
        assertThrows(AuthzException.class,()->d.verify(c,keys,Instant.ofEpochSecond(d.deadline())));
        var retry=bind(c,p,child(p,c));
        assertThrows(AuthzException.class,()->new Delegation(d.ingress(),retry.execution(),retry.bound(),d.issuerProof()).verify(c,keys,Instant.now()));
    }
    @Test void competingCommandsHaveAUniqueWinnerUnderDatabaseWriterLock() throws Exception {
        var p=parent("run-1");var start=new CountDownLatch(1);var pool=Executors.newFixedThreadPool(2);
        try {
            var wins=new java.util.ArrayList<java.util.concurrent.Future<Boolean>>();
            for(int i=0;i<2;i++){
                var c=command(p,"r","work",100L+i,0); var b=child(p,c);
                wins.add(pool.submit(()->{start.await();try{bind(c,p,b);return true;}catch(AuthzException failure){
                    assertEquals(AuthzErrorCode.CONTEXT_CONFLICT,failure.code());return false;}}));
            }
            start.countDown();assertNotEquals(wins.get(0).get(10,TimeUnit.SECONDS),wins.get(1).get(10,TimeUnit.SECONDS));
            assertEquals(1,rows("auth_studio_listing_submission"));
        } finally { pool.shutdownNow(); }
    }
}
