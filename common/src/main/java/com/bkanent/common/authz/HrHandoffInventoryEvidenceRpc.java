package com.bkanent.common.authz;

import static com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.time.Instant;
import java.util.*;

/** 本案已受理原独审请求的来源证登记/查询；只返回本库盘点进度，绝不返回执行票。 */
public interface HrHandoffInventoryEvidenceRpc {
    String GROUP="handoff-hr-inventory-evidence-isolated-v1",VERSION="1.0",SWITCH="handoff.hr-rehearsal.inventory-evidence-rpc-enabled";
    enum Mode { SOURCE_RECHECK, PREPARE_RECHECK, FINAL_RECHECK, COMMIT_RECHECK }
    enum Step { BEGIN, ANCHOR, PAGE, STATUS, ABANDON }
    enum State { COLLECTING, READY, VERIFIED, ABANDONED, FAILED }
    Reply evidence(Request request);
    // 原命令只读状态，绝不创建盘点游标、执行票或续展原用户授权。
    default CurrentView inspectCurrent(Request request){throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);}
    enum CurrentState { CURRENT, DEADLINE_EXPIRED, PERMISSION_WITHDRAWN, AUTH_CONTEXT_CHANGED }
    record CurrentView(String requestProof,CurrentState state,String withdrawnPermission,long issued,long expires,String keyId,String signature) implements Serializable {
        private static final String PURPOSE="bkanent:auth-to-marketing:hr-original-command-current:v1";
        public CurrentView{
            AuthzContract.hash(requestProof);AuthzContract.require(state!=null);
            AuthzContract.require(state==CurrentState.PERMISSION_WITHDRAWN
                    ?MarketingHandoffOperations.FINALIZE.equals(withdrawnPermission):withdrawnPermission==null);
            AuthzContract.period(issued,expires,8);AuthzContract.signature(AuthzContract.ALGORITHM,keyId,signature);
        }
        private byte[] bytes(){return ascii(requestProof+"\n"+state.name()+"\n"+(withdrawnPermission==null?"-":withdrawnPermission)
                +"\n"+issued+"\n"+expires+"\n"+keyId);}
        public static CurrentView sign(Request q,CurrentState state,String withdrawn,Instant now,String keyId,PrivateKey signer){
            AuthzContract.require(q!=null&&q.step()==Step.BEGIN);
            var u=new CurrentView(q.proofId(),state,withdrawn,now.getEpochSecond(),q.expires(),keyId,null);
            return new CurrentView(u.requestProof,state,withdrawn,u.issued,u.expires,keyId,signed(PURPOSE,u.bytes(),signer));
        }
        public void verify(Request q,Pin auth,Instant now){
            AuthzContract.check(q!=null&&q.step()==Step.BEGIN&&q.proofId().equals(requestProof)&&issued>=q.issued()&&expires<=q.expires(),AuthzErrorCode.PERMISSION_DENIED);
            check(PURPOSE,bytes(),issued,expires,keyId,signature,auth,now);
        }
    }

    Observation observe(DomainQuery request);
    Recorded record(DomainRecord request);

    record Request(Target target,UUID userRequest,String command,Mode mode,Step step,UUID attempt,
                   HrHandoffDomainAnchor anchor,HrHandoffManifestPage page,UUID nonce,long issued,long expires,String keyId,String signature) implements Serializable {
        private static final String PURPOSE="bkanent:marketing-to-auth:hr-inventory-evidence:v1";
        public Request {
            AuthzContract.require(target!=null&&userRequest!=null&&mode!=null&&step!=null&&nonce!=null);
            AuthzContract.hash(command);AuthzContract.period(issued,expires,8);AuthzContract.signature(AuthzContract.ALGORITHM,keyId,signature);
            AuthzContract.require((step==Step.BEGIN)==(attempt==null)
                    &&(step==Step.ANCHOR)==(anchor!=null)&&(step==Step.PAGE)==(page!=null));
            // 域原签必须存在；实际验该域可信签名及原capture/根仍由Auth独立完成。
            if(anchor!=null)AuthzContract.require(anchor.sourceSignature()!=null&&anchor.rights().signature()!=null);
            if(page!=null)AuthzContract.require(page.signature()!=null);
        }
        private byte[] bytes(){
            String payload=anchor!=null?digest(anchor.sourceSignature()+"\n"+anchor.rights().signature())
                    :page!=null?digest(page.signature()):"-";
            return ascii(target.binding()+"\n"+userRequest+"\n"+command+"\n"+mode.name()+"\n"+step.name()+"\n"
                    +(attempt==null?"-":attempt)+"\n"+payload+"\n"+nonce+"\n"+issued+"\n"+expires+"\n"+keyId);
        }
        private String proofId(){return digest(new String(bytes(),StandardCharsets.US_ASCII)+"\n"+signature);}
        public static Request sign(Target target,UUID userRequest,String command,Mode mode,Step step,UUID attempt,HrHandoffDomainAnchor anchor,
                                   HrHandoffManifestPage page,Instant now,String id,PrivateKey signer){
            var u=new Request(target,userRequest,command,mode,step,attempt,anchor,page,UUID.randomUUID(),now.getEpochSecond(),now.getEpochSecond()+8,id,null);
            return new Request(target,userRequest,command,mode,step,attempt,anchor,page,u.nonce,u.issued,u.expires,id,signed(PURPOSE,u.bytes(),signer));
        }
        public void verify(Pin trusted,Instant now){check(PURPOSE,bytes(),issued,expires,keyId,signature,trusted,now);}
    }

    record Reply(String requestProof,UUID attempt,Mode mode,State state,Map<Domain,UUID> captures,long started,int nextFamily,int nextOffset,
                 String verifiedRoot,AuthzErrorCode failure,long issued,long expires,String keyId,String signature) implements Serializable {
        private static final String PURPOSE="bkanent:auth-to-marketing:hr-inventory-evidence:v1";
        public Reply {
            AuthzContract.hash(requestProof);
            AuthzContract.require(attempt!=null&&mode!=null&&state!=null&&captures!=null&&captures.keySet().equals(EnumSet.allOf(Domain.class))
                    &&Set.copyOf(captures.values()).size()==Domain.values().length&&started>0&&nextFamily>=0&&nextFamily<=Family.values().length&&nextOffset>=0);
            AuthzContract.require((state==State.VERIFIED)==(verifiedRoot!=null)&&(state==State.FAILED)==(failure!=null)
                    &&((state!=State.READY&&state!=State.VERIFIED)||(nextFamily==Family.values().length&&nextOffset==0))
                    &&(state!=State.COLLECTING||nextFamily<Family.values().length));
            if(verifiedRoot!=null)AuthzContract.hash(verifiedRoot);
            captures=Map.copyOf(captures);
            AuthzContract.period(issued,expires,8);AuthzContract.signature(AuthzContract.ALGORITHM,keyId,signature);
        }
        private byte[] bytes(){
            var ids=Arrays.stream(Domain.values()).map(d->d.name()+":"+captures.get(d)).toList();
            return ascii(requestProof+"\n"+attempt+"\n"+mode.name()+"\n"+state.name()+"\n"+String.join("\n",ids)+"\n"+started+"\n"+nextFamily+"\n"+nextOffset+"\n"
                    +(verifiedRoot==null?"-":verifiedRoot)+"\n"+(failure==null?"-":failure.name())+"\n"+issued+"\n"+expires+"\n"+keyId);
        }
        public static Reply sign(Request request,UUID attempt,State state,Map<Domain,UUID> captures,long started,int nextFamily,int nextOffset,
                                 String verifiedRoot,AuthzErrorCode failure,Instant now,String id,PrivateKey signer){
            var u=new Reply(request.proofId(),attempt,request.mode(),state,captures,started,nextFamily,nextOffset,verifiedRoot,failure,now.getEpochSecond(),request.expires(),id,null);
            return new Reply(u.requestProof,u.attempt,u.mode,u.state,u.captures,u.started,u.nextFamily,u.nextOffset,u.verifiedRoot,u.failure,u.issued,u.expires,id,
                    signed(PURPOSE,u.bytes(),signer));
        }
        public void verify(Request q,Pin trusted,Instant now){
            AuthzContract.check(q!=null&&q.proofId().equals(requestProof)&&mode==q.mode()&&(q.attempt()==null||q.attempt().equals(attempt))
                    &&issued>=q.issued()&&expires<=q.expires()&&(verifiedRoot==null||verifiedRoot.equals(q.target().manifestDigest())),AuthzErrorCode.PERMISSION_DENIED);
            check(PURPOSE,bytes(),issued,expires,keyId,signature,trusted,now);
        }
    }
    /** 本域后台只读页前直接查原命令与本域实际capture。不是读其他源或写业务的凭证。 */
    record DomainQuery(Target target,UUID userRequest,String command,Mode mode,UUID attempt,Domain domain,UUID capture,UUID nonce,
                       long issued,long expires,String keyId,String signature) implements Serializable {
        public DomainQuery{
            AuthzContract.require(target!=null&&userRequest!=null&&mode!=null&&attempt!=null&&domain!=null&&capture!=null&&nonce!=null);
            AuthzContract.hash(command);AuthzContract.period(issued,expires,8);AuthzContract.signature(AuthzContract.ALGORITHM,keyId,signature);
        }
        private String purpose(){return "bkanent:domain-to-auth:hr-inventory-observation:v1:"+purposeToken(domain);}
        private byte[] bytes(){return ascii(target.binding()+"\n"+userRequest+"\n"+command+"\n"+mode.name()+"\n"+attempt+"\n"+domain.name()+"\n"
                +capture+"\n"+nonce+"\n"+issued+"\n"+expires+"\n"+keyId);}
        private String proofId(){return digest(new String(bytes(),StandardCharsets.US_ASCII)+"\n"+signature);}
        public static DomainQuery sign(Target target,UUID request,String command,Mode mode,UUID attempt,Domain domain,UUID capture,Instant now,String id,PrivateKey signer){
            var u=new DomainQuery(target,request,command,mode,attempt,domain,capture,UUID.randomUUID(),now.getEpochSecond(),now.getEpochSecond()+8,id,null);
            return new DomainQuery(target,request,command,mode,attempt,domain,capture,u.nonce,u.issued,u.expires,id,signed(u.purpose(),u.bytes(),signer));
        }
        public void verify(Pin trusted,Instant now){check(purpose(),bytes(),issued,expires,keyId,signature,trusted,now);}
    }
    record Observation(String queryProof,long issued,long expires,String keyId,String signature) implements Serializable {
        private static final String PURPOSE="bkanent:auth-to-domain:hr-inventory-observation:v1";
        public Observation{AuthzContract.hash(queryProof);AuthzContract.period(issued,expires,8);AuthzContract.signature(AuthzContract.ALGORITHM,keyId,signature);}
        private byte[] bytes(){return ascii(queryProof+"\n"+issued+"\n"+expires+"\n"+keyId);}
        public static Observation sign(DomainQuery q,Instant now,String id,PrivateKey signer){
            var u=new Observation(q.proofId(),now.getEpochSecond(),q.expires(),id,null);
            return new Observation(u.queryProof,u.issued,u.expires,id,signed(PURPOSE,u.bytes(),signer));
        }
        public void verify(DomainQuery q,Pin trusted,Instant now){
            AuthzContract.check(q!=null&&q.proofId().equals(queryProof)&&issued>=q.issued()&&expires<=q.expires(),AuthzErrorCode.PERMISSION_DENIED);
            check(PURPOSE,bytes(),issued,expires,keyId,signature,trusted,now);
        }
    }
    /** 只可登记本域原capture的真签锚或原签页；域不能开启案、借用别域或批准。 */
    record DomainRecord(DomainQuery query,HrHandoffDomainAnchor anchor,HrHandoffManifestPage page,String signature) implements Serializable {
        public DomainRecord{
            AuthzContract.require(query!=null&&(anchor==null)!=(page==null));
            if(anchor!=null)AuthzContract.require(anchor.domain()==query.domain()&&anchor.capture().equals(query.capture())
                    &&anchor.sourceSignature()!=null&&anchor.rights().signature()!=null);
            else AuthzContract.require(page.domain()==query.domain()&&page.capture().equals(query.capture())&&page.signature()!=null);
            AuthzContract.signature(AuthzContract.ALGORITHM,query.keyId(),signature);
        }
        private String purpose(){return "bkanent:domain-to-auth:hr-inventory-record:v1:"+purposeToken(query.domain());}
        private byte[] bytes(){
            var payload=anchor!=null?digest(anchor.sourceSignature()+"\n"+anchor.rights().signature()):digest(page.signature());
            return ascii(query.proofId()+"\n"+(anchor!=null?"ANCHOR":"PAGE")+"\n"+payload);
        }
        private String proofId(){return digest(new String(bytes(),StandardCharsets.US_ASCII)+"\n"+signature);}
        public static DomainRecord sign(DomainQuery query,HrHandoffDomainAnchor anchor,HrHandoffManifestPage page,PrivateKey signer){
            var u=new DomainRecord(query,anchor,page,null);
            return new DomainRecord(query,anchor,page,signed(u.purpose(),u.bytes(),signer));
        }
        public void verify(Pin pin,Instant now){
            query.verify(pin,now);check(purpose(),bytes(),query.issued(),query.expires(),query.keyId(),signature,pin,now);
        }
    }
    record Recorded(String recordProof,int nextFamily,int nextOffset,State state,long issued,long expires,String keyId,String signature) implements Serializable {
        private static final String PURPOSE="bkanent:auth-to-domain:hr-inventory-record:v1";
        public Recorded{
            AuthzContract.hash(recordProof);AuthzContract.require(nextFamily>=0&&nextFamily<=Family.values().length&&nextOffset>=0&&state!=null);
            AuthzContract.period(issued,expires,8);AuthzContract.signature(AuthzContract.ALGORITHM,keyId,signature);
        }
        private byte[] bytes(){return ascii(recordProof+"\n"+nextFamily+"\n"+nextOffset+"\n"+state.name()+"\n"+issued+"\n"+expires+"\n"+keyId);}
        public static Recorded sign(DomainRecord q,int nextFamily,int nextOffset,State state,Instant now,String id,PrivateKey signer){
            var u=new Recorded(q.proofId(),nextFamily,nextOffset,state,now.getEpochSecond(),q.query().expires(),id,null);
            return new Recorded(u.recordProof,u.nextFamily,u.nextOffset,u.state,u.issued,u.expires,id,signed(PURPOSE,u.bytes(),signer));
        }
        public void verify(DomainRecord q,Pin trusted,Instant now){
            AuthzContract.check(q!=null&&q.proofId().equals(recordProof)&&issued>=q.query().issued()&&expires<=q.query().expires(),AuthzErrorCode.PERMISSION_DENIED);
            check(PURPOSE,bytes(),issued,expires,keyId,signature,trusted,now);
        }
    }
    private static byte[] ascii(String text){return text.getBytes(StandardCharsets.US_ASCII);}
    private static String signed(String purpose,byte[] body,PrivateKey signer){
        return ServiceIdentityCrypto.encodeSignature(ServiceIdentityCrypto.sign(purpose,AuthzContract.ALGORITHM,body,signer));
    }
    private static void check(String purpose,byte[] body,long issued,long expires,String id,String signature,Pin pin,Instant now){
        try{
            AuthzContract.check(pin!=null&&pin.id().equals(id)&&signature!=null&&now.getEpochSecond()>=issued&&now.getEpochSecond()<expires
                    &&ServiceIdentityCrypto.verify(purpose,AuthzContract.ALGORITHM,body,ServiceIdentityCrypto.decodeSignature(signature),pin.key()),
                    AuthzErrorCode.PERMISSION_DENIED);
        }catch(IllegalArgumentException invalid){throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
    }
}
