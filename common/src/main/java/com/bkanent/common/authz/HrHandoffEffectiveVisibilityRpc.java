package com.bkanent.common.authz;

import com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.time.Instant;
import java.util.UUID;

public interface HrHandoffEffectiveVisibilityRpc {
    String GROUP="handoff-hr-case-effective-visibility-isolated-v1",VERSION="1.0",SWITCH="handoff.hr-rehearsal.case-visibility-enabled";
    Proof check(Query request);
    default Proof checkStore(StoreQuery request){throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
    enum Purpose { VISIBLE_AFTER_COMPLETE, RELEASE_PREPARED }
    record Query(Purpose use,Domain domain,UUID caseRef,long version,String target,String receipt,UUID nonce,long issued,long expires,String keyId,String signature)
            implements Serializable {
        public Query {
            AuthzContract.require(use!=null && domain!=null && caseRef!=null && version>0 && nonce!=null);
            AuthzContract.hash(target); AuthzContract.hash(receipt); AuthzContract.period(issued,expires,8);
            AuthzContract.signature(AuthzContract.ALGORITHM,keyId,signature);
        }
        public static Query sign(Domain d,UUID c,long v,String t,String receipt,Instant now,String id,PrivateKey key) {
            return sign(Purpose.VISIBLE_AFTER_COMPLETE,d,c,v,t,receipt,now,id,key);
        }
        public static Query sign(Purpose use,Domain d,UUID c,long v,String t,String receipt,Instant now,String id,PrivateKey key) {
            var q=new Query(use,d,c,v,t,receipt,UUID.randomUUID(),now.getEpochSecond(),now.getEpochSecond()+8,id,null);
            return new Query(use,d,c,v,t,receipt,q.nonce,q.issued,q.expires,id,signed(q.purpose(),q.bytes(),key));
        }
        String purpose() { return "bkanent:domain-to-marketing:hr-case-visibility:v1:"+HrHandoffCompletionEvidence.purposeToken(domain)+":"+HrHandoffCompletionEvidence.purposeToken(use); }
        byte[] bytes() { return ascii(use.name()+"\n"+domain.name()+"\n"+caseRef+"\n"+version+"\n"+target+"\n"+receipt+"\n"+nonce+"\n"+issued+"\n"+expires+"\n"+keyId); }
        String binding() { return HrHandoffCompletionEvidence.digest(new String(bytes(),StandardCharsets.US_ASCII)+"\n"+signature); }
        public void verify(Pin pin,Instant now) { require(purpose(),bytes(),issued,expires,keyId,signature,pin,now); }
    }
    /** Listing 已核本读请求的原始 Auth 上下文。Marketing 复核确切原稿、原房、同版及实际指定人后另签。 */
    record StoreQuery(Query base,String run,String purpose,long company,long store,long actor,long broker,String ingress,String signature)
            implements Serializable {
        private static final String PURPOSE="bkanent:listing-to-marketing:hr-store-continuation-read:v1";
        public StoreQuery {
            var key=HrHandoffStoreContinuation.parse(run);
            if(base==null||base.use()!=Purpose.VISIBLE_AFTER_COMPLETE||base.domain()!=Domain.LISTING||key==null
                    ||!base.caseRef().equals(key.caseRef())||base.version()!=key.caseVersion()
                    ||!("MARKETING_DRAFT_CREATE".equals(purpose)||"MARKETING_DRAFT_CONFIRM".equals(purpose))
                    ||company<1||store<1||actor<1||broker<1)throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
            AuthzContract.hash(ingress);
            AuthzContract.signature(AuthzContract.ALGORITHM,base.keyId(),signature);
        }
        public static StoreQuery sign(Query q,String run,String purpose,long company,long store,long actor,long broker,String ingress,PrivateKey key){
            var draft=new StoreQuery(q,run,purpose,company,store,actor,broker,ingress,null);
            return new StoreQuery(q,run,purpose,company,store,actor,broker,ingress,signed(PURPOSE,draft.bytes(),key));
        }
        private byte[] bytes(){return ascii(base.binding()+"\n"+run+"\n"+purpose+"\n"+company+"\n"+store+"\n"+actor+"\n"+broker+"\n"+ingress);}
        String binding(){return HrHandoffCompletionEvidence.digest(PURPOSE+"\n"+new String(bytes(),StandardCharsets.US_ASCII)+"\n"+signature);}
        public void verify(Pin pin,Instant now){
            base.verify(pin,now);require(PURPOSE,bytes(),base.issued(),base.expires(),base.keyId(),signature,pin,now);
        }
    }
    record Proof(String query,long issued,long expires,String keyId,String signature) implements Serializable {
        private static final String PURPOSE="bkanent:marketing-to-domain:hr-case-visible:v1";
        public Proof { AuthzContract.hash(query);AuthzContract.period(issued,expires,8);AuthzContract.signature(AuthzContract.ALGORITHM,keyId,signature); }
        public static Proof sign(Query q,Instant now,String id,PrivateKey key) {
            var p=new Proof(q.binding(),now.getEpochSecond(),q.expires(),id,null);
            return new Proof(p.query,p.issued,p.expires,id,signed(PURPOSE,p.bytes(),key));
        }
        private static final String STORE_PROOF="bkanent:marketing-to-listing:hr-store-continuation-visible:v1";
        public static Proof signStore(StoreQuery q,Instant now,String id,PrivateKey key){
            var p=new Proof(q.binding(),now.getEpochSecond(),q.base().expires(),id,null);
            return new Proof(p.query,p.issued,p.expires,id,signed(STORE_PROOF,p.bytes(),key));
        }
        public void verifyStore(StoreQuery q,Pin pin,Instant now){
            AuthzContract.check(q!=null&&q.binding().equals(query)&&issued>=q.base().issued()&&expires<=q.base().expires(),
                    AuthzErrorCode.PERMISSION_DENIED);
            require(STORE_PROOF,bytes(),issued,expires,keyId,signature,pin,now);
        }
        byte[] bytes() { return ascii(query+"\n"+issued+"\n"+expires+"\n"+keyId); }
        public void verify(Query q,Pin pin,Instant now) {
            AuthzContract.check(q!=null && q.binding().equals(query) && issued>=q.issued() && expires<=q.expires(),AuthzErrorCode.PERMISSION_DENIED);
            require(PURPOSE,bytes(),issued,expires,keyId,signature,pin,now);
        }
    }
    private static byte[] ascii(String s) { return s.getBytes(StandardCharsets.US_ASCII); }
    private static String signed(String purpose,byte[] value,PrivateKey key) {
        return ServiceIdentityCrypto.encodeSignature(ServiceIdentityCrypto.sign(purpose,AuthzContract.ALGORITHM,value,key));
    }
    private static void require(String purpose,byte[] value,long issued,long expires,String id,String sig,Pin pin,Instant now) {
        try {
            AuthzContract.check(pin!=null && pin.id().equals(id) && sig!=null && now.getEpochSecond()>=issued && now.getEpochSecond()<expires
                    && ServiceIdentityCrypto.verify(purpose,AuthzContract.ALGORITHM,value,ServiceIdentityCrypto.decodeSignature(sig),pin.key()),AuthzErrorCode.PERMISSION_DENIED);
        } catch (IllegalArgumentException invalid) { throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }
    }
}
