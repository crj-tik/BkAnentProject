package com.bkanent.common.authz;

import static com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.time.Instant;
import java.util.UUID;

/** 同案待核/approved原账本状态和无提交局部占位释放的窄证。不是身份、业务访问或执行许可。 */
public interface HrHandoffCommandStateRpc {
    String GROUP="handoff-hr-command-state-isolated-v1",VERSION="1.0",SWITCH="handoff.hr-rehearsal.command-state-enabled";
    enum Purpose { AUTH_PENDING, AUTH_APPROVED, RELEASE_PARTIAL, COMMITTED_EFFECT }
    Proof state(Query request);

    record Query(Target target,UUID request,String command,Purpose purpose,Domain domain,String partialRef,UUID nonce,
                 long issued,long expires,String keyId,String signature) implements Serializable {
        private static final String PURPOSE="bkanent:hr-handoff:command-state-query:v1";
        public Query{
            AuthzContract.require(target!=null&&request!=null&&purpose!=null&&nonce!=null);
            AuthzContract.hash(command);
            if(purpose==Purpose.RELEASE_PARTIAL||purpose==Purpose.COMMITTED_EFFECT){AuthzContract.require(domain!=null);AuthzContract.hash(partialRef);}
            else AuthzContract.require(domain==null&&partialRef==null);
            AuthzContract.period(issued,expires,8);AuthzContract.signature(AuthzContract.ALGORITHM,keyId,signature);
        }
        private byte[] bytes(){return ascii(target.binding()+"\n"+request+"\n"+command+"\n"+purpose.name()+"\n"
                +(domain==null?"AUTH":domain.name())+"\n"+(partialRef==null?"-":partialRef)+"\n"+nonce+"\n"+issued+"\n"+expires+"\n"+keyId);}
        private String digest(){return HrHandoffCompletionEvidence.digest(new String(bytes(),StandardCharsets.US_ASCII)+"\n"+signature);}
        public static Query sign(Target t,UUID request,String command,Purpose purpose,Domain domain,String partialRef,Instant now,String keyId,PrivateKey key){
            var u=new Query(t,request,command,purpose,domain,partialRef,UUID.randomUUID(),now.getEpochSecond(),now.getEpochSecond()+8,keyId,null);
            return new Query(t,request,command,purpose,domain,partialRef,u.nonce,u.issued,u.expires,keyId,signed(PURPOSE,u.bytes(),key));
        }
        public void verify(Pin trusted,Instant now){verifySignature(PURPOSE,bytes(),issued,expires,keyId,signature,trusted,now);}
    }
    record Proof(String queryDigest,Purpose purpose,String approval,long issued,long expires,String keyId,String signature) implements Serializable {
        private static final String PURPOSE="bkanent:marketing-to-hr:command-state-proof:v1";
        public Proof{
            AuthzContract.hash(queryDigest);AuthzContract.require(purpose!=null);
            if(purpose==Purpose.AUTH_APPROVED||purpose==Purpose.COMMITTED_EFFECT)AuthzContract.hash(approval);else AuthzContract.require(approval==null);
            AuthzContract.period(issued,expires,8);AuthzContract.signature(AuthzContract.ALGORITHM,keyId,signature);
        }
        private byte[] bytes(){return ascii(queryDigest+"\n"+purpose.name()+"\n"+(approval==null?"-":approval)+"\n"+issued+"\n"+expires+"\n"+keyId);}
        public static Proof sign(Query q,String approval,Instant now,String keyId,PrivateKey signer){
            var u=new Proof(q.digest(),q.purpose(),approval,now.getEpochSecond(),q.expires(),keyId,null);
            return new Proof(u.queryDigest,u.purpose,u.approval,u.issued,u.expires,keyId,signed(PURPOSE,u.bytes(),signer));
        }
        public void verify(Query q,Pin trusted,Instant now){
            AuthzContract.check(q.digest().equals(queryDigest)&&purpose==q.purpose()&&issued>=q.issued()&&expires<=q.expires(),AuthzErrorCode.PERMISSION_DENIED);
            verifySignature(PURPOSE,bytes(),issued,expires,keyId,signature,trusted,now);
        }
    }
    private static byte[] ascii(String s){return s.getBytes(StandardCharsets.US_ASCII);}
    private static String signed(String purpose,byte[] body,PrivateKey key){
        return ServiceIdentityCrypto.encodeSignature(ServiceIdentityCrypto.sign(purpose,AuthzContract.ALGORITHM,body,key));
    }
    private static void verifySignature(String purpose,byte[] bytes,long issued,long expires,String keyId,String signature,Pin expected,Instant now){
        try{AuthzContract.check(expected!=null&&expected.id().equals(keyId)&&signature!=null&&now.getEpochSecond()>=issued&&now.getEpochSecond()<expires
                &&ServiceIdentityCrypto.verify(purpose,AuthzContract.ALGORITHM,bytes,ServiceIdentityCrypto.decodeSignature(signature),expected.key()),AuthzErrorCode.PERMISSION_DENIED);}
        catch(IllegalArgumentException invalid){throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
    }
}
