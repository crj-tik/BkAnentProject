package com.bkanent.common.authz;

import static com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.time.Instant;
import java.util.*;

/** 仅真实原独审已完成、四域实际最终无效果回执和全新当前根的同案提交短核准。 */
public interface HrHandoffFinalActivateRpc {
    String GROUP="handoff-hr-final-activate-isolated-v1",VERSION="1.0",SWITCH="handoff.hr-rehearsal.final-activate-enabled";
    Reply authorize(Request q);
    record DomainProof(HrHandoffDomainFinalPageRpc.Command command,HrHandoffDomainFinalPageRpc.View view) implements Serializable{
        public DomainProof{AuthzContract.require(command!=null&&view!=null&&command.signature()!=null&&view.signature()!=null);}
    }
    record Request(Target target,UUID originalRequest,String command,String approval,UUID preparedAttempt,UUID finalAttempt,UUID commitAttempt,
                   Map<Domain,DomainProof> domains,UUID nonce,long issued,long expires,String keyId,String signature) implements Serializable{
        private static final String PURPOSE="bkanent:marketing-to-auth:hr-final-activate-request:v1";
        public Request {
            AuthzContract.require(target!=null&&originalRequest!=null&&preparedAttempt!=null&&finalAttempt!=null&&commitAttempt!=null
                    &&!preparedAttempt.equals(finalAttempt)&&!preparedAttempt.equals(commitAttempt)&&!finalAttempt.equals(commitAttempt)&&domains!=null
                    &&domains.keySet().equals(EnumSet.allOf(Domain.class))&&nonce!=null);
            domains=Map.copyOf(domains);AuthzContract.hash(command);AuthzContract.hash(approval);
            AuthzContract.period(issued,expires,8);AuthzContract.signature(AuthzContract.ALGORITHM,keyId,signature);
        }
        private byte[] bytes(){
            var nested=Arrays.stream(Domain.values()).map(d->d.name()+":"+digest(domains.get(d).command().signature()+"\n"+domains.get(d).view().signature())).toList();
            return ascii(target.binding()+"\n"+originalRequest+"\n"+command+"\n"+approval+"\n"+preparedAttempt+"\n"+finalAttempt+"\n"+commitAttempt
                    +"\n"+String.join("\n",nested)+"\n"+nonce+"\n"+issued+"\n"+expires+"\n"+keyId);
        }
        private String proof(){return digest(new String(bytes(),StandardCharsets.US_ASCII)+"\n"+signature);}
        public static Request sign(Target t,UUID original,String command,String approval,UUID prepare,UUID end,UUID commit,
                                   Map<Domain,DomainProof> domains,Instant now,String id,PrivateKey key){
            long stamp=now.getEpochSecond();var u=new Request(t,original,command,approval,prepare,end,commit,domains,UUID.randomUUID(),stamp,stamp+8,id,null);
            return new Request(t,original,command,approval,prepare,end,commit,domains,u.nonce(),stamp,stamp+8,id,signed(PURPOSE,u.bytes(),key));
        }
        public void verify(Pin market,Instant now){verifySignature(PURPOSE,bytes(),issued,expires,keyId,signature,market,now);}
        public String fence(){
            return digest(approval+"\n"+String.join("\n",Arrays.stream(Domain.values()).map(d->domains.get(d).view().preparedReceipt()).toList()));
        }
    }
    record Reply(String requestProof,UserSeal activation,long issued,long expires,String keyId,String signature) implements Serializable{
        private static final String PURPOSE="bkanent:auth-to-marketing:hr-final-activate-reply:v1";
        public Reply{
            AuthzContract.hash(requestProof);AuthzContract.require(activation!=null&&activation.action()==Action.ACTIVATE&&activation.signature()!=null);
            AuthzContract.period(issued,expires,8);AuthzContract.signature(AuthzContract.ALGORITHM,keyId,signature);
        }
        private byte[] bytes(){return ascii(requestProof+"\n"+digest(new String(activation.bytes(),StandardCharsets.US_ASCII)+"\n"+activation.signature())
                +"\n"+issued+"\n"+expires+"\n"+keyId);}
        public static Reply sign(Request q,UserSeal act,Instant now,String id,PrivateKey key){
            var u=new Reply(q.proof(),act,now.getEpochSecond(),Math.min(q.expires(),act.expires()),id,null);
            return new Reply(u.requestProof(),act,u.issued(),u.expires(),id,signed(PURPOSE,u.bytes(),key));
        }
        public void verify(Request q,Pin auth,UserSeal originalReview,Instant now){
            AuthzContract.check(q!=null&&originalReview!=null&&originalReview.action()==Action.INDEPENDENT_REVIEW
                    &&originalReview.target().equals(q.target().binding())&&originalReview.request().equals(q.originalRequest())
                    &&q.approval().equals(digest(Action.INDEPENDENT_REVIEW.name()+"\n"+q.target().binding()+"\n"+originalReview.actor()+"\n"
                    +originalReview.request()+"\n"+originalReview.previousStep()))
                    &&requestProof.equals(q.proof())&&issued>=q.issued()&&expires<=q.expires()&&expires<=activation.expires()
                    &&activation.recipientBroker()==originalReview.recipientBroker(),AuthzErrorCode.PERMISSION_DENIED);
            originalReview.verify(Action.INDEPENDENT_REVIEW,q.target(),q.originalRequest(),originalReview.actor(),originalReview.originalRequestDigest(),
                    originalReview.previousStep(),auth,Instant.ofEpochSecond(originalReview.issued()));
            activation.verify(Action.ACTIVATE,q.target(),HrHandoffAuthorityRpc.activationKey(q.target(),q.originalRequest()),originalReview.actor(),
                    originalReview.originalRequestDigest(),q.fence(),auth,now);
            verifySignature(PURPOSE,bytes(),issued,expires,keyId,signature,auth,now);
        }
    }
    private static byte[] ascii(String s){return s.getBytes(StandardCharsets.US_ASCII);}
    private static String signed(String purpose,byte[] bytes,PrivateKey key){
        return ServiceIdentityCrypto.encodeSignature(ServiceIdentityCrypto.sign(purpose,AuthzContract.ALGORITHM,bytes,key));
    }
    private static void verifySignature(String purpose,byte[] bytes,long issued,long expires,String id,String sig,Pin pin,Instant now){
        try{AuthzContract.check(pin!=null&&pin.id().equals(id)&&sig!=null&&now.getEpochSecond()>=issued&&now.getEpochSecond()<expires
                &&ServiceIdentityCrypto.verify(purpose,AuthzContract.ALGORITHM,bytes,ServiceIdentityCrypto.decodeSignature(sig),pin.key()),AuthzErrorCode.PERMISSION_DENIED);}
        catch(IllegalArgumentException invalid){throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
    }
}
