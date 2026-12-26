package com.bkanent.common.authz;

import static com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.time.Instant;
import java.util.UUID;

/** 仅同案同页最终真源复核短证；不能提交、变更负责人、新授权或给旧页续权。 */
public interface HrHandoffFinalPreparePageRpc {
    String GROUP="handoff-hr-final-prepare-page-isolated-v1",VERSION="1.0",SWITCH="handoff.hr-rehearsal.final-prepare-page-enabled";
    Reply authorize(Request q);
    record Request(Target target,UUID originalRequest,String command,String approval,UUID preparedAttempt,UUID finalAttempt,
                   Domain domain,HrHandoffBatchPlan.Page page,String partialRef,UUID nonce,long issued,long expires,String keyId,String signature) implements Serializable{
        private static final String PURPOSE="bkanent:marketing-to-auth:hr-final-prepare-page-request:v1";
        public Request{
            AuthzContract.require(target!=null&&originalRequest!=null&&preparedAttempt!=null&&finalAttempt!=null
                    &&!preparedAttempt.equals(finalAttempt)&&domain!=null&&page!=null&&page.family().domain()==domain&&nonce!=null
                    &&HrHandoffBatchPlan.canonicalPage(target,page));
            AuthzContract.hash(command);AuthzContract.hash(approval);AuthzContract.hash(partialRef);
            AuthzContract.period(issued,expires,8);AuthzContract.signature(AuthzContract.ALGORITHM,keyId,signature);
        }
        private byte[] bytes(){return ascii(target.binding()+"\n"+originalRequest+"\n"+command+"\n"+approval+"\n"+preparedAttempt+"\n"+finalAttempt
                +"\n"+domain.name()+"\n"+page.digest()+"\n"+partialRef+"\n"+nonce+"\n"+issued+"\n"+expires+"\n"+keyId);}
        private String proof(){return digest(new String(bytes(),StandardCharsets.US_ASCII)+"\n"+signature);}
        public static Request sign(Target t,UUID req,String cmd,String approval,UUID a,UUID b,Domain d,HrHandoffBatchPlan.Page p,String scope,
                                   Instant now,String id,PrivateKey key){
            long stamp=now.getEpochSecond();var u=new Request(t,req,cmd,approval,a,b,d,p,scope,UUID.randomUUID(),stamp,stamp+8,id,null);
            return new Request(t,req,cmd,approval,a,b,d,p,scope,u.nonce(),stamp,stamp+8,id,signed(PURPOSE,u.bytes(),key));
        }
        public void verify(Pin market,Instant now){verifySignature(PURPOSE,bytes(),issued,expires,keyId,signature,market,now);}
    }
    record Reply(String proof,UUID preparedCapture,UUID finalCapture,String source,long recipientBroker,long issued,long expires,String keyId,String signature) implements Serializable {
        private static final String PURPOSE="bkanent:auth-to-domain:hr-final-prepare-page-permit:v1";
        public Reply{
            AuthzContract.hash(proof);AuthzContract.hash(source);
            AuthzContract.require(preparedCapture!=null&&finalCapture!=null&&!preparedCapture.equals(finalCapture)&&recipientBroker>0);
            AuthzContract.period(issued,expires,8);AuthzContract.signature(AuthzContract.ALGORITHM,keyId,signature);
        }
        private byte[] bytes(){return ascii(proof+"\n"+preparedCapture+"\n"+finalCapture+"\n"+source+"\n"+recipientBroker+"\n"+issued+"\n"+expires+"\n"+keyId);}
        public static Reply sign(Request q,UUID old,UUID current,String source,long broker,long deadline,Instant now,String id,PrivateKey key){
            long stamp=now.getEpochSecond();long end=Math.min(deadline,Math.min(q.expires(),stamp+8));
            var u=new Reply(q.proof(),old,current,source,broker,stamp,end,id,null);
            return new Reply(u.proof(),old,current,source,broker,stamp,end,id,signed(PURPOSE,u.bytes(),key));
        }
        public void verify(Request q,Domain domain,Pin market,Pin auth,Instant now){
            AuthzContract.check(q!=null&&domain==q.domain()&&market!=null&&auth!=null&&!market.key().equals(auth.key()),AuthzErrorCode.PERMISSION_DENIED);
            q.verify(market,now);AuthzContract.check(proof.equals(q.proof())&&issued>=q.issued()&&expires<=q.expires(),AuthzErrorCode.PERMISSION_DENIED);
            verifySignature(PURPOSE,bytes(),issued,expires,keyId,signature,auth,now);
        }
    }
    private static byte[] ascii(String s){return s.getBytes(StandardCharsets.US_ASCII);}
    private static String signed(String purpose,byte[] bytes,PrivateKey key){
        return ServiceIdentityCrypto.encodeSignature(ServiceIdentityCrypto.sign(purpose,AuthzContract.ALGORITHM,bytes,key));
    }
    private static void verifySignature(String purpose,byte[] bytes,long issued,long expires,String id,String sig,Pin pin,Instant now){
        try{
            AuthzContract.check(pin!=null&&pin.id().equals(id)&&sig!=null&&now.getEpochSecond()>=issued&&now.getEpochSecond()<expires
                    &&ServiceIdentityCrypto.verify(purpose,AuthzContract.ALGORITHM,bytes,ServiceIdentityCrypto.decodeSignature(sig),pin.key()),AuthzErrorCode.PERMISSION_DENIED);
        }catch(IllegalArgumentException bad){throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
    }
}
