package com.bkanent.common.authz;

import static com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.time.Instant;
import java.util.UUID;

/** 隔离正式交接后台只读域盘点的受理与原任务状态读取。原RPC不等待全域，返回不等于源已完整。 */
public interface HrHandoffDomainSnapshotTaskRpc {
    String GROUP="handoff-hr-domain-snapshot-task-isolated-v1",VERSION="1.0",SWITCH="handoff.hr-rehearsal.domain-snapshot-task-enabled";
    String CUSTOMER_GROUP=GROUP+"-customer",LISTING_GROUP=GROUP+"-listing",MARKETING_GROUP=GROUP+"-marketing",AGENT_GROUP=GROUP+"-agent";
    enum State { NOT_ACCEPTED, ACCEPTED, RUNNING, CAPTURED, FAILED, INTERRUPTED }
    View start(Start input);
    View status(Query input);
    record Key(Target target,UUID userRequest,String command,HrHandoffInventoryEvidenceRpc.Mode mode,UUID attempt,Domain domain,UUID capture) implements Serializable{
        public Key{
            AuthzContract.require(target!=null&&userRequest!=null&&mode!=null&&attempt!=null&&domain!=null&&capture!=null);
            AuthzContract.hash(command);
        }
        String canonical(){return target.binding()+"\n"+userRequest+"\n"+command+"\n"+mode.name()+"\n"+attempt+"\n"+domain.name()+"\n"+capture;}
    }
    record Start(Key key,HrHandoffInventoryEvidenceRpc.Request original,HrHandoffInventoryEvidenceRpc.Reply actual,UUID nonce,
                 long issued,long expires,String keyId,String signature) implements Serializable{
        private static final String PURPOSE="bkanent:marketing-to-domain:hr-snapshot-task-start:v1";
        public Start{
            AuthzContract.require(key!=null&&original!=null&&actual!=null&&nonce!=null&&original.signature()!=null&&actual.signature()!=null);
            AuthzContract.period(issued,expires,8);AuthzContract.signature(AuthzContract.ALGORITHM,keyId,signature);
        }
        private byte[] bytes(){return ascii(key.canonical()+"\n"+digest(original.signature()+"\n"+actual.signature())+"\n"+nonce+"\n"+issued+"\n"+expires+"\n"+keyId);}
        private String proof(){return digest(new String(bytes(),StandardCharsets.US_ASCII)+"\n"+signature);}
        public static Start sign(HrHandoffInventoryEvidenceRpc.Request original,HrHandoffInventoryEvidenceRpc.Reply actual,Domain domain,
                                 Instant now,String id,PrivateKey signer){
            var k=new Key(original.target(),original.userRequest(),original.command(),original.mode(),actual.attempt(),domain,actual.captures().get(domain));
            var u=new Start(k,original,actual,UUID.randomUUID(),now.getEpochSecond(),now.getEpochSecond()+8,id,null);
            return new Start(k,original,actual,u.nonce,u.issued,u.expires,id,signed(PURPOSE,u.bytes(),signer));
        }
        public void verify(Domain local,Pin market,Pin auth,Instant now){
            check(PURPOSE,bytes(),issued,expires,keyId,signature,market,now);
            original.verify(market,now);actual.verify(original,auth,now);
            // 原实际Auth当前收集游标决定要运行哪一域，而不是后台自行扩散。
            AuthzContract.check(key.domain()==local&&key.target().equals(original.target())&&key.userRequest().equals(original.userRequest())
                    &&key.command().equals(original.command())&&key.mode()==original.mode()&&key.attempt().equals(actual.attempt())
                    &&key.capture().equals(actual.captures().get(local))&&actual.state()==HrHandoffInventoryEvidenceRpc.State.COLLECTING
                    &&actual.nextFamily()<Family.values().length&&Family.values()[actual.nextFamily()].domain()==local
                    &&(original.step()==HrHandoffInventoryEvidenceRpc.Step.BEGIN||original.step()==HrHandoffInventoryEvidenceRpc.Step.STATUS),
                    AuthzErrorCode.PERMISSION_DENIED);
        }
    }
    record Query(Key key,UUID nonce,long issued,long expires,String keyId,String signature) implements Serializable{
        private static final String PURPOSE="bkanent:marketing-to-domain:hr-snapshot-task-status:v1";
        public Query{AuthzContract.require(key!=null&&nonce!=null);AuthzContract.period(issued,expires,8);AuthzContract.signature(AuthzContract.ALGORITHM,keyId,signature);}
        private byte[] bytes(){return ascii(key.canonical()+"\n"+nonce+"\n"+issued+"\n"+expires+"\n"+keyId);}
        private String proof(){return digest(new String(bytes(),StandardCharsets.US_ASCII)+"\n"+signature);}
        public static Query sign(Key key,Instant now,String id,PrivateKey signer){
            var u=new Query(key,UUID.randomUUID(),now.getEpochSecond(),now.getEpochSecond()+8,id,null);
            return new Query(key,u.nonce,u.issued,u.expires,id,signed(PURPOSE,u.bytes(),signer));
        }
        public void verify(Domain local,Pin market,Instant now){
            AuthzContract.check(key.domain()==local,AuthzErrorCode.PERMISSION_DENIED);check(PURPOSE,bytes(),issued,expires,keyId,signature,market,now);
        }
    }
    record View(Key key,String requestProof,State state,String root,int pages,AuthzErrorCode failure,long issued,long expires,String keyId,String signature) implements Serializable{
        private static final String PURPOSE="bkanent:domain-to-marketing:hr-snapshot-task-view:v1";
        public View{
            AuthzContract.require(key!=null&&state!=null&&pages>=0);
            AuthzContract.hash(requestProof);AuthzContract.period(issued,expires,8);AuthzContract.signature(AuthzContract.ALGORITHM,keyId,signature);
            AuthzContract.require((state==State.CAPTURED)==(root!=null&&pages>0)
                    &&(state==State.FAILED||state==State.INTERRUPTED)==(failure!=null)
                    &&(state==State.CAPTURED||root==null&&pages==0));
            if(root!=null)AuthzContract.hash(root);
        }
        private byte[] bytes(){return ascii(key.canonical()+"\n"+requestProof+"\n"+state.name()+"\n"+(root==null?"-":root)+"\n"+pages+"\n"
                +(failure==null?"-":failure.name())+"\n"+issued+"\n"+expires+"\n"+keyId);}
        public static View sign(Start q,State state,String root,int pages,AuthzErrorCode fail,Instant now,String id,PrivateKey signer){
            return signedView(q.key(),q.proof(),q.expires(),state,root,pages,fail,now,id,signer);
        }
        public static View sign(Query q,State state,String root,int pages,AuthzErrorCode fail,Instant now,String id,PrivateKey signer){
            return signedView(q.key(),q.proof(),q.expires(),state,root,pages,fail,now,id,signer);
        }
        private static View signedView(Key key,String proof,long expires,State state,String root,int pages,AuthzErrorCode fail,Instant now,String id,PrivateKey signer){
            var u=new View(key,proof,state,root,pages,fail,now.getEpochSecond(),expires,id,null);
            return new View(key,proof,state,root,pages,fail,u.issued,u.expires,id,signed(PURPOSE,u.bytes(),signer));
        }
        public void verify(Start q,Pin domain,Instant now){verifyExact(q.key(),q.proof(),q.issued(),q.expires(),domain,now);}
        public void verify(Query q,Pin domain,Instant now){verifyExact(q.key(),q.proof(),q.issued(),q.expires(),domain,now);}
        private void verifyExact(Key expected,String proof,long start,long end,Pin pin,Instant now){
            AuthzContract.check(key.equals(expected)&&requestProof.equals(proof)&&issued>=start&&expires<=end,AuthzErrorCode.PERMISSION_DENIED);
            check(PURPOSE,bytes(),issued,expires,keyId,signature,pin,now);
        }
    }
    private static byte[] ascii(String s){return s.getBytes(StandardCharsets.US_ASCII);}
    private static String signed(String purpose,byte[] body,PrivateKey signer){
        return ServiceIdentityCrypto.encodeSignature(ServiceIdentityCrypto.sign(purpose,AuthzContract.ALGORITHM,body,signer));
    }
    private static void check(String purpose,byte[] body,long issued,long expires,String id,String signature,Pin pin,Instant now){
        try{AuthzContract.check(pin!=null&&pin.id().equals(id)&&signature!=null&&now.getEpochSecond()>=issued&&now.getEpochSecond()<expires
                &&ServiceIdentityCrypto.verify(purpose,AuthzContract.ALGORITHM,body,ServiceIdentityCrypto.decodeSignature(signature),pin.key()),
                AuthzErrorCode.PERMISSION_DENIED);}
        catch(IllegalArgumentException bad){throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
    }
}
