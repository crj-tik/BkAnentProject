package com.bkanent.common.authz;

import static com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.time.Instant;
import java.util.UUID;

/** 只核已发生的原独审请求和本次完整原根，不是一般委托或任意业务票接口。 */
public interface HrHandoffBackgroundReviewRpc {
    String GROUP="handoff-hr-background-review-isolated-v1",VERSION="1.0",SWITCH="handoff.hr-rehearsal.background-review-enabled";
    Reply reviewed(Request request);
    record Request(Target target,UUID userRequest,String command,UUID sourceAttempt,UUID nonce,long issued,long expires,String keyId,String signature) implements Serializable{
        private static final String PURPOSE="bkanent:marketing-to-auth:hr-background-review:v1";
        public Request{
            AuthzContract.require(target!=null&&userRequest!=null&&sourceAttempt!=null&&nonce!=null);
            AuthzContract.hash(command);AuthzContract.period(issued,expires,8);AuthzContract.signature(AuthzContract.ALGORITHM,keyId,signature);
        }
        byte[] bytes(){return ascii(target.binding()+"\n"+userRequest+"\n"+command+"\n"+sourceAttempt+"\n"+nonce+"\n"+issued+"\n"+expires+"\n"+keyId);}
        private String proof(){return digest(new String(bytes(),StandardCharsets.US_ASCII)+"\n"+signature);}
        public static Request sign(Target t,UUID request,String command,UUID attempt,Instant now,String id,PrivateKey signer){
            var u=new Request(t,request,command,attempt,UUID.randomUUID(),now.getEpochSecond(),now.getEpochSecond()+8,id,null);
            return new Request(t,request,command,attempt,u.nonce,u.issued,u.expires,id,signed(PURPOSE,u.bytes(),signer));
        }
        public void verify(Pin trusted,Instant now){check(PURPOSE,bytes(),issued,expires,keyId,signature,trusted,now);}
    }
    record Reply(String requestProof,UserSeal actual,long issued,long expires,String keyId,String signature) implements Serializable{
        private static final String PURPOSE="bkanent:auth-to-marketing:hr-background-review:v1";
        public Reply{
            AuthzContract.hash(requestProof);AuthzContract.require(actual!=null&&actual.action()==Action.INDEPENDENT_REVIEW&&actual.signature()!=null);
            AuthzContract.period(issued,expires,8);AuthzContract.signature(AuthzContract.ALGORITHM,keyId,signature);
        }
        private byte[] bytes(){return ascii(requestProof+"\n"+digest(new String(actual.bytes(),StandardCharsets.US_ASCII)+"\n"+actual.signature())
                +"\n"+issued+"\n"+expires+"\n"+keyId);}
        public static Reply sign(Request q,UserSeal actual,Instant now,String id,PrivateKey signer){
            var u=new Reply(q.proof(),actual,now.getEpochSecond(),Math.min(q.expires(),actual.expires()),id,null);
            return new Reply(u.requestProof,u.actual,u.issued,u.expires,id,signed(PURPOSE,u.bytes(),signer));
        }
        public void verify(Request q,long originalReviewer,String originalAccept,Pin trusted,Instant now){
            AuthzContract.check(q!=null&&q.proof().equals(requestProof)&&issued>=q.issued()&&expires<=q.expires()&&expires<=actual.expires(),
                    AuthzErrorCode.PERMISSION_DENIED);
            check(PURPOSE,bytes(),issued,expires,keyId,signature,trusted,now);
            actual.verify(Action.INDEPENDENT_REVIEW,q.target(),q.userRequest(),originalReviewer,actual.originalRequestDigest(),originalAccept,trusted,now);
        }
    }
    private static byte[] ascii(String s){return s.getBytes(StandardCharsets.US_ASCII);}
    private static String signed(String p,byte[] b,PrivateKey key){return ServiceIdentityCrypto.encodeSignature(ServiceIdentityCrypto.sign(p,AuthzContract.ALGORITHM,b,key));}
    private static void check(String p,byte[] b,long issued,long expires,String id,String signature,Pin pin,Instant now){
        try{AuthzContract.check(pin!=null&&pin.id().equals(id)&&signature!=null&&now.getEpochSecond()>=issued&&now.getEpochSecond()<expires
                &&ServiceIdentityCrypto.verify(p,AuthzContract.ALGORITHM,b,ServiceIdentityCrypto.decodeSignature(signature),pin.key()),AuthzErrorCode.PERMISSION_DENIED);}
        catch(IllegalArgumentException invalid){throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
    }
}
