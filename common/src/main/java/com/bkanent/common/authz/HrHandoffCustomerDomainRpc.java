package com.bkanent.common.authz;

import com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.time.Instant;
import java.util.UUID;

/** Customer 真正全量本域与执行窄口；旧观察、人员请求或用户凭据不能直调。 */
public interface HrHandoffCustomerDomainRpc {
    String GROUP="handoff-hr-customer-domain-isolated-v1",VERSION="1.0",SWITCH="handoff.hr-rehearsal.customer-domain-enabled";
    SourceSeal source(Cut req);
    HrHandoffAuthorityRpc.RightsSeal rights(Cut req);
    DomainReceipt apply(Write req);
    enum Read { SOURCE, RIGHTS }
    record Cut(Read use,Target target,SourceSeal source,UUID nonce,long issued,long expires,String keyId,String signature) implements Serializable {
        public Cut {
            AuthzContract.require(use!=null && target!=null && nonce!=null && (use==Read.RIGHTS)==(source!=null));
            AuthzContract.period(issued,expires,8);AuthzContract.signature(AuthzContract.ALGORITHM,keyId,signature);
        }
        private String purpose() { return "bkanent:marketing-to-customer:hr-case-domain:v1:"+HrHandoffCompletionEvidence.purposeToken(use); }
        private byte[] bytes() {
            String prior=source==null?"-":HrHandoffCompletionEvidence.digest(new String(source.bytes(),StandardCharsets.US_ASCII)+"\n"+source.signature());
            return ascii(use.name()+"\n"+target.binding()+"\n"+prior+"\n"+nonce+"\n"+issued+"\n"+expires+"\n"+keyId);
        }
        public static Cut sign(Read use,Target t,SourceSeal exact,UUID nonce,Instant now,String id,PrivateKey key) {
            var q=new Cut(use,t,exact,nonce,now.getEpochSecond(),now.getEpochSecond()+8,id,null);
            return new Cut(use,t,exact,nonce,q.issued,q.expires,id,signed(q.purpose(),q.bytes(),key));
        }
        public void verify(Read expected,Pin pin,Instant now) { AuthzContract.check(use==expected,AuthzErrorCode.PERMISSION_DENIED); verifySigned(purpose(),bytes(),issued,expires,keyId,signature,pin,now); }
    }
    record Write(Effect effect,Target target,String approved,String source,String prepared,UserSeal auth,UUID nonce,
                 long issued,long expires,String keyId,String signature) implements Serializable {
        public Write {
            AuthzContract.require(effect!=null && target!=null && auth!=null && nonce!=null);
            AuthzContract.hash(approved);AuthzContract.hash(source);
            if (effect==Effect.EFFECTIVE) AuthzContract.hash(prepared); else AuthzContract.require(prepared==null);
            AuthzContract.period(issued,expires,8);AuthzContract.signature(AuthzContract.ALGORITHM,keyId,signature);
        }
        public String purpose() { return effect==Effect.EFFECTIVE?"bkanent:marketing-to-customer:hr-case-effective-cas:v1":"bkanent:marketing-to-customer:hr-case-prepare-cas:v1"; }
        public byte[] bytes() {
            String base=target.binding()+"\n"+approved+"\n"+source+"\n";
            if(effect==Effect.EFFECTIVE) base+=prepared+"\n";
            return ascii(base+nonce+"\n"+issued+"\n"+expires+"\n"+keyId+"\n"+new String(auth.bytes(),StandardCharsets.US_ASCII)+"\n"+auth.signature());
        }
        public static Write sign(Effect effect,Target t,String approved,String source,String prepared,UserSeal auth,UUID nonce,Instant now,String id,PrivateKey key) {
            var w=new Write(effect,t,approved,source,prepared,auth,nonce,now.getEpochSecond(),now.getEpochSecond()+8,id,null);
            return new Write(effect,t,approved,source,prepared,auth,nonce,w.issued,w.expires,id,signed(w.purpose(),w.bytes(),key));
        }
        public void verify(Pin pin,Instant now) { verifySigned(purpose(),bytes(),issued,expires,keyId,signature,pin,now); }
    }
    private static byte[] ascii(String text) { return text.getBytes(StandardCharsets.US_ASCII); }
    private static String signed(String purpose,byte[] bytes,PrivateKey key) {
        return ServiceIdentityCrypto.encodeSignature(ServiceIdentityCrypto.sign(purpose,AuthzContract.ALGORITHM,bytes,key));
    }
    private static void verifySigned(String p,byte[] body,long start,long until,String id,String sig,Pin pin,Instant now) {
        try { AuthzContract.check(pin!=null && pin.id().equals(id) && sig!=null && now.getEpochSecond()>=start && now.getEpochSecond()<until
                && ServiceIdentityCrypto.verify(p,AuthzContract.ALGORITHM,body,ServiceIdentityCrypto.decodeSignature(sig),pin.key()),AuthzErrorCode.PERMISSION_DENIED); }
        catch (IllegalArgumentException malformed) { throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }
    }
}
