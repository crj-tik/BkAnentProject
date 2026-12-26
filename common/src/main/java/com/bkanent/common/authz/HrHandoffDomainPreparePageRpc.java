package com.bkanent.common.authz;

import static com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.time.Instant;
import java.util.*;

/** 仅实际获准的同唯一正式交接原页；状态观察不能办业务写，逐页事实不等于整域准备。 */
public interface HrHandoffDomainPreparePageRpc {
    String GROUP="handoff-hr-domain-prepare-page-isolated-v1",VERSION="1.0",SWITCH="handoff.hr-rehearsal.domain-prepare-page-enabled";
    enum Action { OBSERVE, PREPARE }
    enum State { NOT_ACCEPTED, PREPARED_NO_EFFECT }
    View observe(Command original);
    View prepare(Command original);

    record Command(Action action,HrHandoffBatchPrepareRpc.Request request,HrHandoffBatchPrepareRpc.Reply permit,
                   UUID nonce,long issued,long expires,String keyId,String signature) implements Serializable{
        private static final String PURPOSE="bkanent:marketing-to-domain:hr-prepare-page-command:v1";
        public Command{
            AuthzContract.require(action!=null&&request!=null&&permit!=null&&nonce!=null
                    &&request.signature()!=null&&permit.signature()!=null);
            AuthzContract.period(issued,expires,8);AuthzContract.signature(AuthzContract.ALGORITHM,keyId,signature);
        }
        private byte[] bytes(){
            return ascii(action.name()+"\n"+digest(request.signature()+"\n"+permit.signature())+"\n"+nonce+"\n"+issued+"\n"+expires+"\n"+keyId);
        }
        private String proof(){return digest(new String(bytes(),StandardCharsets.US_ASCII)+"\n"+signature);}
        public static Command sign(Action action,HrHandoffBatchPrepareRpc.Request request,HrHandoffBatchPrepareRpc.Reply permit,
                                   Instant now,String keyId,PrivateKey signer){
            long issued=now.getEpochSecond(),expires=Math.min(request.expires(),permit.expires());
            var c=new Command(action,request,permit,UUID.randomUUID(),issued,expires,keyId,null);
            return new Command(action,request,permit,c.nonce(),issued,expires,keyId,signed(PURPOSE,c.bytes(),signer));
        }
        public void verify(Action expected,Domain actual,Pin marketing,Pin auth,Instant now){
            AuthzContract.check(expected==action&&issued>=request.issued()&&issued>=permit.issued()
                    &&expires<=request.expires()&&expires<=permit.expires(),AuthzErrorCode.PERMISSION_DENIED);
            permit.verify(request,actual,marketing,auth,now);
            verified(PURPOSE,bytes(),issued,expires,keyId,signature,marketing,now);
        }
    }
    record View(String proof,Domain domain,String target,String page,State state,String partialRef,String receipt,
                int count,boolean pagesSealed,long issued,long expires,String keyId,String signature) implements Serializable{
        private static final String PURPOSE="bkanent:domain-to-marketing:hr-prepare-page-view:v1";
        public View{
            AuthzContract.hash(proof);AuthzContract.hash(target);AuthzContract.hash(page);
            AuthzContract.require(domain!=null&&state!=null&&count>=0&&count<=HrHandoffJdbcPages.PAGE_SIZE);
            if(state==State.PREPARED_NO_EFFECT){AuthzContract.hash(partialRef);AuthzContract.hash(receipt);}
            else AuthzContract.require(partialRef==null&&receipt==null&&count==0&&!pagesSealed);
            AuthzContract.period(issued,expires,8);AuthzContract.signature(AuthzContract.ALGORITHM,keyId,signature);
        }
        private byte[] bytes(){return ascii(String.join("\n",proof,domain.name(),target,page,state.name(),
                Objects.toString(partialRef,"-"),Objects.toString(receipt,"-"),Integer.toString(count),Boolean.toString(pagesSealed),
                Long.toString(issued),Long.toString(expires),keyId));}
        public static View sign(Command c,State state,String localScope,String receipt,int count,boolean sealed,Instant now,String id,PrivateKey signer){
            var q=c.request();
            var u=new View(c.proof(),q.domain(),q.target().binding(),q.page().digest(),state,localScope,receipt,count,sealed,now.getEpochSecond(),c.expires(),id,null);
            u.requirePage(c);return new View(u.proof(),u.domain(),u.target(),u.page(),u.state(),u.partialRef(),u.receipt(),u.count(),
                    u.pagesSealed(),u.issued(),u.expires(),id,signed(PURPOSE,u.bytes(),signer));
        }
        private void requirePage(Command c){
            var q=c.request();var p=q.page();
            boolean end=p.last()&&(p.family().ordinal()+1==Family.values().length||Family.values()[p.family().ordinal()+1].domain()!=q.domain());
            AuthzContract.check(proof.equals(c.proof())&&domain==q.domain()&&target.equals(q.target().binding())&&page.equals(p.digest())
                    &&issued>=c.issued()&&expires<=c.expires()
                    &&(state==State.PREPARED_NO_EFFECT?count==p.items().size()&&pagesSealed==end:c.action()==Action.OBSERVE),
                    AuthzErrorCode.PERMISSION_DENIED);
        }
        public void verify(Command c,Pin authoritativeDomain,Instant now){
            requirePage(c);verified(PURPOSE,bytes(),issued,expires,keyId,signature,authoritativeDomain,now);
        }
    }
    private static byte[] ascii(String s){return s.getBytes(StandardCharsets.US_ASCII);}
    private static String signed(String purpose,byte[] data,PrivateKey key){
        return ServiceIdentityCrypto.encodeSignature(ServiceIdentityCrypto.sign(purpose,AuthzContract.ALGORITHM,data,key));
    }
    private static void verified(String purpose,byte[] body,long issued,long expires,String id,String sig,Pin pin,Instant now){
        try{
            AuthzContract.check(pin!=null&&pin.id().equals(id)&&sig!=null&&now.getEpochSecond()>=issued&&now.getEpochSecond()<expires
                    &&ServiceIdentityCrypto.verify(purpose,AuthzContract.ALGORITHM,body,ServiceIdentityCrypto.decodeSignature(sig),pin.key()),
                    AuthzErrorCode.PERMISSION_DENIED);
        }catch(IllegalArgumentException invalid){throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
    }
}
