package com.bkanent.common.authz;

import static com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.time.Instant;
import java.util.UUID;

/** 一次既有同案准备页的专用技术凭证，仅无效果准备；不能用作用户、审批、提交、普通读写或其他页授权。 */
public interface HrHandoffBatchPrepareRpc {
    String GROUP="handoff-hr-batch-prepare-isolated-v1",VERSION="1.0",SWITCH="handoff.hr-rehearsal.batch-prepare-enabled";
    Reply authorize(Request request);

    record Request(Target target,UUID originalRequest,String command,String approval,UUID attempt,Domain domain,
                   HrHandoffBatchPlan.Page page,UUID nonce,long issued,long expires,String keyId,String signature) implements Serializable{
        private static final String PURPOSE="bkanent:marketing-to-auth:hr-batch-prepare-request:v1";
        public Request{
            AuthzContract.require(target!=null&&originalRequest!=null&&attempt!=null&&domain!=null&&page!=null&&nonce!=null
                    &&page.family().domain()==domain&&HrHandoffBatchPlan.canonicalPage(target,page));
            AuthzContract.hash(command);AuthzContract.hash(approval);AuthzContract.period(issued,expires,8);
            AuthzContract.signature(AuthzContract.ALGORITHM,keyId,signature);
        }
        private byte[] bytes(){return ascii(target.binding()+"\n"+originalRequest+"\n"+command+"\n"+approval+"\n"+attempt+"\n"
                +domain.name()+"\n"+page.digest()+"\n"+nonce+"\n"+issued+"\n"+expires+"\n"+keyId);}
        private String digest(){return HrHandoffCompletionEvidence.digest(new String(bytes(),StandardCharsets.US_ASCII)+"\n"+signature);}
        public static Request sign(Target t,UUID req,String command,String approval,UUID attempt,Domain d,HrHandoffBatchPlan.Page page,
                                   Instant now,String id,PrivateKey signer){
            var u=new Request(t,req,command,approval,attempt,d,page,UUID.randomUUID(),now.getEpochSecond(),now.getEpochSecond()+8,id,null);
            return new Request(t,req,command,approval,attempt,d,page,u.nonce(),u.issued(),u.expires(),id,signed(PURPOSE,u.bytes(),signer));
        }
        public void verify(Pin market,Instant now){checkSignature(PURPOSE,bytes(),issued,expires,keyId,signature,market,now);}
    }
    record Reply(String requestDigest,UUID capture,String source,long recipientBroker,long issued,long expires,
                 String keyId,String signature) implements Serializable{
        private static final String PURPOSE="bkanent:auth-to-domain:hr-batch-prepare-permit:v1";
        public Reply{
            AuthzContract.hash(requestDigest);AuthzContract.hash(source);AuthzContract.require(capture!=null&&recipientBroker>0);
            AuthzContract.period(issued,expires,8);AuthzContract.signature(AuthzContract.ALGORITHM,keyId,signature);
        }
        private byte[] bytes(){return ascii(requestDigest+"\n"+capture+"\n"+source+"\n"+recipientBroker+"\n"+issued+"\n"+expires+"\n"+keyId);}
        public static Reply sign(Request request,UUID capture,String source,long broker,long actualDeadline,Instant now,String id,PrivateKey signer){
            long issued=now.getEpochSecond(),expires=Math.min(actualDeadline,Math.min(request.expires(),issued+8));
            var u=new Reply(request.digest(),capture,source,broker,issued,expires,id,null);
            return new Reply(u.requestDigest,u.capture,u.source,u.recipientBroker,u.issued,u.expires,id,signed(PURPOSE,u.bytes(),signer));
        }
        public void verify(Request request,Domain actual,Pin marketing,Pin auth,Instant now){
            AuthzContract.check(request!=null&&actual!=null&&request.domain()==actual&&marketing!=null&&auth!=null
                    &&!marketing.key().equals(auth.key()),AuthzErrorCode.PERMISSION_DENIED);
            request.verify(marketing,now);
            AuthzContract.check(request.digest().equals(requestDigest)&&issued>=request.issued()&&expires<=request.expires(),
                    AuthzErrorCode.PERMISSION_DENIED);
            checkSignature(PURPOSE,bytes(),issued,expires,keyId,signature,auth,now);
        }
    }
    private static byte[] ascii(String s){return s.getBytes(StandardCharsets.US_ASCII);}
    private static String signed(String purpose,byte[] bytes,PrivateKey key){
        return ServiceIdentityCrypto.encodeSignature(ServiceIdentityCrypto.sign(purpose,AuthzContract.ALGORITHM,bytes,key));
    }
    private static void checkSignature(String purpose,byte[] bytes,long issued,long expires,String id,String signature,Pin pin,Instant now){
        try{AuthzContract.check(pin!=null&&pin.id().equals(id)&&signature!=null&&now.getEpochSecond()>=issued&&now.getEpochSecond()<expires
                &&ServiceIdentityCrypto.verify(purpose,AuthzContract.ALGORITHM,bytes,ServiceIdentityCrypto.decodeSignature(signature),pin.key()),AuthzErrorCode.PERMISSION_DENIED);}
        catch(IllegalArgumentException invalid){throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
    }
}
