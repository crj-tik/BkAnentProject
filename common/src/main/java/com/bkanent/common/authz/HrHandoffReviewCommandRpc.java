package com.bkanent.common.authz;

import com.bkanent.common.security.ServiceIdentityCrypto;
import static com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.time.Instant;
import java.util.UUID;

/** 独立、明确启用的原独审待核命令入口。不是活执行票，不替代旧整域授权或正式批准。 */
public interface HrHandoffReviewCommandRpc {
    String GROUP="handoff-hr-review-command-isolated-v1",VERSION="1.0",SWITCH="handoff.hr-rehearsal.review-command-enabled";
    IntentReceipt remember(IntentRequest request);
    Observation observe(IntentRequest request);

    record IntentRequest(Target target,RequestBinding original,String credentialDigest,AuthzResponse ingress,
                         UUID userRequest,UserSeal accepted,long issued,long expires,String keyId,String signature) implements Serializable {
        private static final String PURPOSE="bkanent:marketing-to-auth:hr-review-command-intent:v1";
        public IntentRequest {
            AuthzContract.require(target!=null&&original!=null&&ingress!=null&&userRequest!=null&&accepted!=null);
            AuthzContract.hash(credentialDigest);AuthzContract.period(issued,expires,8);
            AuthzContract.signature(AuthzContract.ALGORITHM,keyId,signature);
        }
        public String originalDigest(){return digest(AuthzCanonicalHash.requestBindingHash(original)+"\n"+credentialDigest);}
        private String proofId(){return digest(new String(bytes(),StandardCharsets.US_ASCII)+"\n"+signature);}
        private byte[] bytes(){
            return ascii(target.binding()+"\n"+originalDigest()+"\n"+AuthzCanonicalHash.signedResponseHash(ingress)+"\n"+userRequest+"\n"
                    +digest(new String(accepted.bytes(),StandardCharsets.US_ASCII)+"\n"+accepted.signature())+"\n"+issued+"\n"+expires+"\n"+keyId);
        }
        public static IntentRequest sign(Target target,RequestBinding original,String credentialDigest,AuthzResponse ingress,
                                         UUID userRequest,UserSeal accepted,Instant now,String keyId,PrivateKey key){
            var u=new IntentRequest(target,original,credentialDigest,ingress,userRequest,accepted,now.getEpochSecond(),now.getEpochSecond()+8,keyId,null);
            return new IntentRequest(target,original,credentialDigest,ingress,userRequest,accepted,u.issued,u.expires,keyId,
                    signed(PURPOSE,u.bytes(),key));
        }
        public void verifyCaller(Pin marketing,Instant now){
            checkSignature(PURPOSE,bytes(),issued,expires,keyId,signature,marketing,now);
            // 与原独审 POST 的实际入站方法/路由/正文/请求摘要完全相同，不允许借拒绝或只读入口产生待核命令。
            var ctx=ingress.context();
            String path="/marketing/handoff/cases/"+target.source().caseRef()+"/versions/"+target.version()+"/approve";
            AuthzContract.check("gateway".equals(original.callerService())&&"POST".equals(original.method())
                    &&"marketing-content-service".equals(original.audience())&&original.audience().equals(ctx.audience())
                    &&path.equals(original.originalPath())&&path.equals(original.targetPath())&&original.query().isEmpty()
                    &&original.runId()==null&&original.sessionId()==null&&ctx.runId()==null&&ctx.sessionId()==null
                    &&original.requestId().equals(ctx.requestId())&&original.nonce().equals(ctx.nonce())
                    &&original.policyDigest().equals(ctx.policyDigest())
                    &&AuthzCanonicalHash.resolveRequestHashFromDigest(credentialDigest,original).equals(ctx.requestHash())
                    &&digest(userRequest+"\n"+target.manifestDigest()+"\n").equals(original.bodyHash())
                    &&now.getEpochSecond()<original.expiresAtEpochSecond(),AuthzErrorCode.PERMISSION_DENIED);
        }
    }

    /** 仅证明Auth已持久原待核命令；不准作任何后续阶段执行凭证。 */
    record IntentReceipt(String target,UUID request,long reviewer,String acceptDigest,String commandDigest,long recorded,long deadline,
                         long issued,long expires,String keyId,String signature) implements Serializable {
        private static final String PURPOSE="bkanent:auth-to-marketing:hr-review-command-receipt:v1";
        public IntentReceipt {
            AuthzContract.hash(target);AuthzContract.hash(acceptDigest);AuthzContract.hash(commandDigest);AuthzContract.require(request!=null&&reviewer>0&&recorded>0&&deadline>recorded&&recorded<=issued&&expires<=deadline);
            AuthzContract.period(issued,expires,8);AuthzContract.signature(AuthzContract.ALGORITHM,keyId,signature);
        }
        private byte[] bytes(){return ascii(target+"\n"+request+"\n"+reviewer+"\n"+acceptDigest+"\n"+commandDigest+"\n"+recorded+"\n"+deadline+"\n"+issued+"\n"+expires+"\n"+keyId);}
        public static IntentReceipt sign(Target t,UUID request,long reviewer,String acceptDigest,String commandDigest,long recorded,long deadline,Instant now,String keyId,PrivateKey key){
            long issued=now.getEpochSecond(),expires=Math.min(deadline,issued+8);
            var u=new IntentReceipt(t.binding(),request,reviewer,acceptDigest,commandDigest,recorded,deadline,issued,expires,keyId,null);
            return new IntentReceipt(u.target,u.request,u.reviewer,u.acceptDigest,u.commandDigest,u.recorded,u.deadline,u.issued,u.expires,keyId,signed(PURPOSE,u.bytes(),key));
        }
        public void verify(Target t,UUID request,long reviewer,String acceptDigest,Pin authority,Instant now){
            AuthzContract.check(target.equals(t.binding())&&this.request.equals(request)&&this.reviewer==reviewer&&this.acceptDigest.equals(acceptDigest),AuthzErrorCode.PERMISSION_DENIED);
            checkSignature(PURPOSE,bytes(),issued,expires,keyId,signature,authority,now);
        }
    }
    /** 当前合法原人查询原键，明确区分本库尚无原命令与已存在。不是再次发起独审。 */
    record Observation(String requestProof,IntentReceipt receipt,long issued,long expires,String keyId,String signature) implements Serializable{
        private static final String PURPOSE="bkanent:auth-to-marketing:hr-review-command-observation:v1";
        public Observation{
            AuthzContract.hash(requestProof);AuthzContract.period(issued,expires,8);AuthzContract.signature(AuthzContract.ALGORITHM,keyId,signature);
        }
        private byte[] bytes(){return ascii(requestProof+"\n"+(receipt==null?"-":digest(new String(receipt.bytes(),StandardCharsets.US_ASCII)+"\n"+receipt.signature()))
                +"\n"+issued+"\n"+expires+"\n"+keyId);}
        public static Observation sign(IntentRequest q,IntentReceipt actual,Instant now,String id,PrivateKey signer){
            var u=new Observation(q.proofId(),actual,now.getEpochSecond(),q.expires(),id,null);
            return new Observation(u.requestProof,u.receipt,u.issued,u.expires,id,signed(PURPOSE,u.bytes(),signer));
        }
        public void verify(IntentRequest q,long actor,String accept,Pin auth,Instant now){
            AuthzContract.check(q!=null&&q.proofId().equals(requestProof)&&issued>=q.issued()&&expires<=q.expires(),AuthzErrorCode.PERMISSION_DENIED);
            checkSignature(PURPOSE,bytes(),issued,expires,keyId,signature,auth,now);
            if(receipt!=null)receipt.verify(q.target(),q.userRequest(),actor,accept,auth,now);
        }
    }
    private static byte[] ascii(String text){return text.getBytes(StandardCharsets.US_ASCII);}
    private static String signed(String purpose,byte[] message,PrivateKey key){
        return ServiceIdentityCrypto.encodeSignature(ServiceIdentityCrypto.sign(purpose,AuthzContract.ALGORITHM,message,key));
    }
    private static void checkSignature(String purpose,byte[] message,long issued,long expires,String keyId,String signature,Pin pin,Instant now){
        try{AuthzContract.check(pin!=null&&pin.id().equals(keyId)&&signature!=null&&now.getEpochSecond()>=issued&&now.getEpochSecond()<expires
                &&ServiceIdentityCrypto.verify(purpose,AuthzContract.ALGORITHM,message,ServiceIdentityCrypto.decodeSignature(signature),pin.key()),AuthzErrorCode.PERMISSION_DENIED);}
        catch(IllegalArgumentException bad){throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
    }
}
