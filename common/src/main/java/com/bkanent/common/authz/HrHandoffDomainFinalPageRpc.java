package com.bkanent.common.authz;

import static com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.time.Instant;
import java.util.*;

/** 原案最终复核页专用域回执，末页聚合只表示实际无效果准备，不是提交或已办结。 */
public interface HrHandoffDomainFinalPageRpc {
    String GROUP="handoff-hr-domain-final-page-isolated-v1",VERSION="1.0",SWITCH="handoff.hr-rehearsal.domain-final-page-enabled";
    enum Mode { OBSERVE, FINALIZE }
    enum State { NOT_ACCEPTED, VERIFIED_NO_EFFECT }
    View observe(Command q);
    View finalizePage(Command q);
    record Command(Mode mode,HrHandoffFinalPreparePageRpc.Request request,HrHandoffFinalPreparePageRpc.Reply permit,UUID nonce,
                   long issued,long expires,String keyId,String signature) implements Serializable{
        private static final String PURPOSE="bkanent:marketing-to-domain:hr-final-page-command:v1";
        public Command{
            AuthzContract.require(mode!=null&&request!=null&&permit!=null&&nonce!=null&&request.signature()!=null&&permit.signature()!=null);
            AuthzContract.period(issued,expires,8);AuthzContract.signature(AuthzContract.ALGORITHM,keyId,signature);
        }
        private byte[] bytes(){return ascii(mode.name()+"\n"+digest(request.signature()+"\n"+permit.signature())+"\n"+nonce+"\n"+issued+"\n"+expires+"\n"+keyId);}
        private String proof(){return digest(new String(bytes(),StandardCharsets.US_ASCII)+"\n"+signature);}
        public static Command sign(Mode mode,HrHandoffFinalPreparePageRpc.Request req,HrHandoffFinalPreparePageRpc.Reply permit,Instant now,String id,PrivateKey key){
            long start=now.getEpochSecond(),end=Math.min(req.expires(),permit.expires());
            var u=new Command(mode,req,permit,UUID.randomUUID(),start,end,id,null);
            return new Command(mode,req,permit,u.nonce(),start,end,id,signed(PURPOSE,u.bytes(),key));
        }
        public void verify(Mode expected,Domain d,Pin market,Pin auth,Instant now){
            AuthzContract.check(expected==mode&&issued>=request.issued()&&issued>=permit.issued()&&expires<=request.expires()&&expires<=permit.expires(),AuthzErrorCode.PERMISSION_DENIED);
            permit.verify(request,d,market,auth,now);check(PURPOSE,bytes(),issued,expires,keyId,signature,market,now);
        }
    }
    record View(String commandProof,Domain domain,String target,String page,String partialRef,State state,String finalPageProof,
                int count,String preparedReceipt,long issued,long expires,String keyId,String signature) implements Serializable{
        private static final String PURPOSE="bkanent:domain-to-marketing:hr-final-page-view:v1";
        public View{
            AuthzContract.hash(commandProof);AuthzContract.hash(target);AuthzContract.hash(page);AuthzContract.hash(partialRef);
            AuthzContract.require(domain!=null&&state!=null&&count>=0&&count<=HrHandoffJdbcPages.PAGE_SIZE);
            if(state==State.VERIFIED_NO_EFFECT)AuthzContract.hash(finalPageProof);
            else AuthzContract.require(finalPageProof==null&&count==0&&preparedReceipt==null);
            if(preparedReceipt!=null)AuthzContract.hash(preparedReceipt);
            AuthzContract.period(issued,expires,8);AuthzContract.signature(AuthzContract.ALGORITHM,keyId,signature);
        }
        private byte[] bytes(){return ascii(String.join("\n",commandProof,domain.name(),target,page,partialRef,state.name(),Objects.toString(finalPageProof,"-"),
                Integer.toString(count),Objects.toString(preparedReceipt,"-"),Long.toString(issued),Long.toString(expires),keyId));}
        public static View sign(Command c,HrHandoffFinalPageJournal.Result actual,Instant now,String id,PrivateKey key){
            var q=c.request();
            if(actual!=null&&(!q.partialRef().equals(actual.partialRef())||!q.page().digest().equals(actual.pageDigest())))
                throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
            var u=new View(c.proof(),q.domain(),q.target().binding(),q.page().digest(),q.partialRef(),
                    actual==null?State.NOT_ACCEPTED:State.VERIFIED_NO_EFFECT,actual==null?null:actual.proof(),actual==null?0:actual.count(),
                    actual==null?null:actual.preparedReceipt(),now.getEpochSecond(),c.expires(),id,null);
            u.matches(c);return new View(u.commandProof(),u.domain(),u.target(),u.page(),u.partialRef(),u.state(),u.finalPageProof(),
                    u.count(),u.preparedReceipt(),u.issued(),u.expires(),id,signed(PURPOSE,u.bytes(),key));
        }
        private void matches(Command c){
            var q=c.request();var p=q.page();boolean last=p.last()&&(p.family().ordinal()+1==Family.values().length||Family.values()[p.family().ordinal()+1].domain()!=q.domain());
            AuthzContract.check(commandProof.equals(c.proof())&&domain==q.domain()&&target.equals(q.target().binding())
                    &&page.equals(p.digest())&&partialRef.equals(q.partialRef())&&issued>=c.issued()&&expires<=c.expires()
                    &&(state==State.VERIFIED_NO_EFFECT?count==p.items().size()&&last==(preparedReceipt!=null):c.mode()==Mode.OBSERVE),AuthzErrorCode.PERMISSION_DENIED);
        }
        public void verify(Command c,Pin d,Instant now){matches(c);check(PURPOSE,bytes(),issued,expires,keyId,signature,d,now);}
    }
    private static byte[] ascii(String s){return s.getBytes(StandardCharsets.US_ASCII);}
    private static String signed(String purpose,byte[] data,PrivateKey key){
        return ServiceIdentityCrypto.encodeSignature(ServiceIdentityCrypto.sign(purpose,AuthzContract.ALGORITHM,data,key));
    }
    private static void check(String purpose,byte[] body,long issued,long expires,String id,String sig,Pin pin,Instant now){
        try{AuthzContract.check(pin!=null&&pin.id().equals(id)&&sig!=null&&now.getEpochSecond()>=issued&&now.getEpochSecond()<expires
                &&ServiceIdentityCrypto.verify(purpose,AuthzContract.ALGORITHM,body,ServiceIdentityCrypto.decodeSignature(sig),pin.key()),AuthzErrorCode.PERMISSION_DENIED);}
        catch(IllegalArgumentException bad){throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
    }
}
