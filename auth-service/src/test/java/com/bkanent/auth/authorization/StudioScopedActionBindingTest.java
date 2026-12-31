package com.bkanent.auth.authorization;

import com.bkanent.common.authz.*;
import com.bkanent.common.authz.StudioScopedAction.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import java.security.*;
import java.time.Instant;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static com.bkanent.common.authz.StudioScopedAction.*;

class StudioScopedActionBindingTest {
    private KeyPair authority,gateway,agent;private StudioListingAuthFixture f;private Map<String,PublicKey> keys;
    @BeforeEach void setup()throws Exception{
        var gen=KeyPairGenerator.getInstance("Ed25519");authority=gen.generateKeyPair();gateway=gen.generateKeyPair();agent=gen.generateKeyPair();
        var permissions=new TreeSet<>(List.of("customer.read","listing.read","listing.viewing.appointment.read.own"));
        for(var action:Action.values())permissions.addAll(action.permissions());
        f=new StudioListingAuthFixture(authority,"k-auth",gateway,"k-gateway",agent,"k-agent",123,41,900,1900,100,permissions);
        f.enableScopedActionWithDaySource(123,100,900,1900);keys=Map.of("k-auth",authority.getPublic());
    }
    private String nonce(){byte[] b=new byte[32];new SecureRandom().nextBytes(b);return Base64.getUrlEncoder().withoutPadding().encodeToString(b);}
    private String id(){return UUID.randomUUID().toString();}
    private record Parent(RequestBinding request,String credential,Delegation d){}
    private Parent parent(String run,String path){
        long now=Instant.now().getEpochSecond();var req=new RequestBinding("gateway",AGENT,"POST",path,path,List.of(),id(),null,null,"b".repeat(64),"c".repeat(64),nonce(),now,now+30);
        String token=f.token(),credential=AuthzCanonicalHash.credentialDigest(token);
        var proof=AuthzSignature.sign(new CallerProof("gateway","auth-service",AuthzRpcOperation.RESOLVE_REQUEST_AUTHORIZATION,req.requestId(),AuthzCanonicalHash.resolveRequestHash(token,req),req.nonce(),now,now+30,AuthzContract.ALGORITHM,"k-gateway",null),gateway.getPrivate());
        var i=f.provider.resolveRequestAuthorization(token,req,proof);var child=execution(i,i.context().allowedOperations(),"d".repeat(64),run);
        return new Parent(req,credential,new Delegation(i,child,f.provider.bindExecution(i,child,proof(child,AuthzRpcOperation.BIND_EXECUTION,AuthzCanonicalHash.executionBindingRequestHash(i,child)))));
    }
    private Parent parent(String run){return parent(run,"/agent/studio/v3/conversations/test/messages");}
    private ExecutionBinding execution(AuthzResponse entry,List<String> operations,String digest,String run){
        long now=Instant.now().getEpochSecond();return new ExecutionBinding(AGENT,entry.context().actorId(),run,"original-session",operations,entry.context().requestHash(),
            digest,entry.context().policyDigest(),id(),nonce(),now,now+25,AuthzContract.ALGORITHM);
    }
    private CallerProof proof(ExecutionBinding b,AuthzRpcOperation op,String hash){return AuthzSignature.sign(new CallerProof(AGENT,"auth-service",op,b.requestId(),hash,b.nonce(),b.issuedAtEpochSecond(),b.expiresAtEpochSecond(),AuthzContract.ALGORITHM,"k-agent",null),agent.getPrivate());}
    private Command command(Parent p,Action action,String target,long version,String work){return new Command("key-"+work,work,p.d.execution().runId(),"original-session",action,target,version,"a".repeat(64),AuthzCanonicalHash.signedResponseHash(p.d.ingress()));}
    private Delegation bind(Parent p,Command c){
        var b=execution(p.d.ingress(),c.action().permissions(),c.digest(),c.runId());
        var grant=f.provider.bindStudioScopedAction(c,p.d,b,p.request,p.credential,proof(b,BIND_RPC,bindingHash(c,p.d,b,p.request,p.credential)));
        return new Delegation(p.d.ingress(),b,grant.bound(),grant.issuerProof());
    }
    private int count(){return f.jdbc.queryForObject("SELECT COUNT(*) FROM auth_studio_scoped_action",Integer.class);}
    @Test void everyFrozenActionUsesActualAuthRoleAndOnlyDayActionsProveRealMembership()throws Exception{
        int n=0;for(var action:Action.values()){
            var p=parent("run-"+n);var c=command(p,action,"target-"+n,3,"work-"+n);var d=bind(p,c);d.verify(c,keys,Instant.now());
            assertEquals(action.permissions(),d.bound().context().allowedOperations());assertEquals(p.request.bodyHash(),d.issuerProof().ingressBodyHash());
            if(action.requiresDayStore()){assertEquals(1900,d.issuerProof().dayStore().attributed().business());assertEquals(900,d.issuerProof().dayStore().current().organization());}else assertNull(d.issuerProof().dayStore());
            assertTrue(d.deadline()<=p.d.deadline());assertEquals(++n,count());
            var ser=new com.bkanent.common.serialize.Fastjson2ConstructorSerialization();var bytes=new java.io.ByteArrayOutputStream();var out=ser.serialize(null,bytes);out.writeObject(d);out.flushBuffer();
            var restored=ser.deserialize(null,new java.io.ByteArrayInputStream(bytes.toByteArray())).readObject(Delegation.class);restored.verify(c,keys,Instant.now());
        }
    }
    @Test void sameCommandRetryDoesNotMakeAnotherLedgerAndDifferentTargetActionAndWorkRejected(){
        var p=parent("same-run");var c=command(p,Action.SIGNING_PRECHECK,"listing-a",3,"same-work");var d=bind(p,c);d.verify(c,keys,Instant.now());bind(p,c).verify(c,keys,Instant.now());assertEquals(1,count());
        for(var changed:List.of(command(p,c.action(),"listing-b",3,"same-work"),command(p,c.action(),"listing-a",4,"same-work"),command(p,Action.SIGNING_DRAFT,"listing-a",3,"same-work"),command(p,c.action(),"listing-a",3,"other-work"))){
            assertThrows(AuthzException.class,()->d.verify(changed,keys,Instant.now()));assertThrows(AuthzException.class,()->bind(p,changed));}
        assertThrows(AuthzException.class,()->d.verify(c,keys,Instant.ofEpochSecond(d.deadline())));
    }
    @Test void wrongOriginalPathAndNoCurrentRolesNoDayProofNoLedger(){
        var wrong=parent("wrong","/agent/studio/works");var wc=command(wrong,Action.MARKETING_INDEPENDENT_TEXT_SUBMIT,"draft-id",1,"bad-work");assertThrows(AuthzException.class,()->bind(wrong,wc));assertEquals(0,count());
        var p=parent("stale");var c=command(p,Action.SIGNING_DRAFT,"listing-a",3,"w");f.jdbc.update("DELETE FROM auth_work_store_membership_event WHERE user_id=123");
        assertThrows(AuthzException.class,()->bind(p,c));assertEquals(0,count());
        var p2=parent("revoke");var c2=command(p2,Action.SIGNING_PRECHECK,"listing-a",3,"w2");
        f.repository.mutateRole(702,"TEST_STUDIO_ROLE_CHANGE",db->db.update("DELETE FROM auth_role_permission WHERE role_id=702 AND permission_code='customer.read'"));assertThrows(AuthzException.class,()->bind(p2,c2));assertEquals(0,count());
    }

    private void admit(Parent p,Command c,ApprovalAnchor anchor){
        var b=execution(p.d.ingress(),c.action().permissions(),c.digest(),c.runId());
        assertTrue(f.provider.admitStudioScopedApproval(c,p.d,b,p.request,p.credential,anchor,proof(b,ADMIT_RPC,approvalBindingHash(c,p.d,b,p.request,p.credential,anchor,null))));
    }
    private Delegation approved(Parent p,Command c,ApprovalResume resume){
        var b=execution(p.d.ingress(),c.action().permissions(),c.digest(),c.runId());
        var grant=f.provider.bindStudioScopedApprovedAction(c,p.d,b,p.request,p.credential,resume,proof(b,RESUME_RPC,approvalBindingHash(c,p.d,b,p.request,p.credential,null,resume)));
        return new Delegation(p.d.ingress(),b,grant.bound(),grant.issuerProof());
    }
    @Test void originalApprovalLedgerMustMatchFullIntentAndCurrentCallbackAndDoesNotIssueBeforeApproval(){
        String run="review-run",work="review-work";
        var p=parent(run);var c=command(p,Action.SIGNING_DRAFT,"listing-a",3,work);var anchor=new ApprovalAnchor("review-1","e".repeat(64),1);
        admit(p,c,anchor);admit(p,c,anchor);assertEquals(0,count());
        assertThrows(AuthzException.class,()->bind(p,c));
        var cb=parent(run,"/agent/supervisor/approvals/callback");var cc=command(cb,c.action(),c.targetId(),3,work);
        var resume=new ApprovalResume(anchor,"f".repeat(64),cb.d.execution().executionHash());
        assertThrows(AuthzException.class,()->bind(cb,cc));
        for(var changed:List.of(command(cb,c.action(),"listing-b",3,work),command(cb,c.action(),c.targetId(),4,work),
                command(cb,Action.SIGNING_PRECHECK,c.targetId(),3,work),command(cb,c.action(),c.targetId(),3,"bad-work"))){
            assertThrows(AuthzException.class,()->approved(cb,changed,resume));}
        assertThrows(AuthzException.class,()->approved(cb,cc,new ApprovalResume(new ApprovalAnchor(anchor.approvalId(),anchor.subjectHash(),2),resume.decisionHash(),resume.approvalExecutionHash())));
        assertThrows(AuthzException.class,()->approved(cb,cc,new ApprovalResume(anchor,resume.decisionHash(),"0".repeat(64))));
        assertThrows(AuthzException.class,()->approved(p,c,new ApprovalResume(anchor,resume.decisionHash(),p.d.execution().executionHash())));
        assertEquals(0,count());
        var d=approved(cb,cc,resume);d.verify(cc,keys,Instant.now());
        assertEquals(p.request.bodyHash(),d.issuerProof().ingressBodyHash());assertEquals(1900,d.issuerProof().dayStore().attributed().business());
        approved(cb,cc,resume).verify(cc,keys,Instant.now());assertEquals(1,count());
    }
    @Test void approvalCannotRestoreRevokedRolesOrUnadmittedOriginalWork(){
        var p=parent("lost-run");var c=command(p,Action.SIGNING_PRECHECK,"listing-a",3,"lost-work");
        var anchor=new ApprovalAnchor("review-2","e".repeat(64),1);admit(p,c,anchor);
        var cb=parent("lost-run","/agent/supervisor/approvals/callback");var cc=command(cb,c.action(),c.targetId(),3,c.workId());
        var resume=new ApprovalResume(anchor,"f".repeat(64),cb.d.execution().executionHash());
        var foreign=parent("not-admitted","/agent/supervisor/approvals/callback");
        assertThrows(AuthzException.class,()->approved(foreign,command(foreign,c.action(),c.targetId(),3,c.workId()),resume));
        f.repository.mutateRole(702,"TEST_STUDIO_ROLE_REVOKE",db->db.update("DELETE FROM auth_role_permission WHERE role_id=702 AND permission_code='customer.read'"));
        assertThrows(AuthzException.class,()->approved(cb,cc,resume));assertEquals(0,count());
    }
    @Test void genericBindingCannotBeReplayedAsScopedGrantAndDisabledOptInFails(){
        var p=parent("one");var c=command(p,Action.SIGNING_PRECHECK,"listing",0,"work");assertThrows(AuthzException.class,()->p.d.verify(c,keys,Instant.now()));
        f.properties.setStudioScopedActionEnabled(false);assertThrows(AuthzException.class,()->bind(p,c));assertEquals(0,count());
    }
}
