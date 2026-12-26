package com.bkanent.common.authz;

import com.bkanent.common.security.ServiceIdentityCrypto;
import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.security.PublicKey;
import java.time.Instant;
import java.util.EnumSet;
import java.util.List;
import java.util.UUID;

/** 读观察、本人确认、独立审核、准备回执、正式生效各用不同目的，不能互当权限。 */
public final class HrHandoffCompletionEvidence {
    private static final String PURPOSE="bkanent:hr-handoff:completion:v1:";
    private HrHandoffCompletionEvidence() { }
    public enum Domain { CUSTOMER, LISTING, MARKETING, AGENT }
    public enum Family {
        CUSTOMER_PROFILES(Domain.CUSTOMER), CUSTOMER_OPEN_INQUIRIES(Domain.CUSTOMER), CUSTOMER_SCOPE_CONTINUITY(Domain.CUSTOMER),
        LISTING_UNSIGNED(Domain.LISTING), LISTING_PENDING_SIGNING(Domain.LISTING), LISTING_RETURNED_SIGNING(Domain.LISTING),
        LISTING_PENDING_TRANSFER(Domain.LISTING), LISTING_RETURNED_TRANSFER(Domain.LISTING), LISTING_APPOINTMENTS_AND_OTHER_WORK(Domain.LISTING),
        MARKETING_MATERIALS(Domain.MARKETING), MARKETING_MATERIAL_RIGHTS(Domain.MARKETING), MARKETING_DRAFTS(Domain.MARKETING),
        MARKETING_CONFIRM(Domain.MARKETING), MARKETING_VERIFY(Domain.MARKETING), MARKETING_RESEND(Domain.MARKETING), MARKETING_RIGHTS_DISPOSITION(Domain.MARKETING),
        AGENT_WAIT_LOGIN(Domain.AGENT), AGENT_UNKNOWN_RESULT(Domain.AGENT), AGENT_RECOVERY_AND_OTHER_WORK(Domain.AGENT);
        private final Domain domain;
        Family(Domain domain) { this.domain=domain; }
        public Domain domain() { return domain; }
    }
    public enum Action { RECIPIENT_ACCEPT, INDEPENDENT_REVIEW, INDEPENDENT_REJECT, REVIEW_REVOKE, ACTIVATE, REVIEW_RECEIPT_READ, RECIPIENT_MANIFEST_READ, REVIEW_MANIFEST_READ, RECIPIENT_STATUS_READ, REVIEW_STATUS_READ }
    public enum Effect { PREPARED_NO_EFFECT, EFFECTIVE }
    public record Target(HrHandoffCustomerOriginRpc.CaseSource source,long originalStore,long version,String manifestDigest)
            implements Serializable {
        public Target {
            AuthzContract.require(source!=null && originalStore>0 && version>0);
            AuthzContract.hash(manifestDigest);
        }
        public String binding() { return digest(caseKey(source,originalStore)+"\n"+version+"\n"+manifestDigest); }
    }
    /** 只识别营销域签发的新版申请站内跟进全量，不能借既有 MARKETING_CONFIRM 名称授权其他旧渠道。 */
    public static String v2PublicationFollowUpCoverage(Target target,List<Item> items){
        return digest("marketing-hr-v2-publication-follow-up:scope:v1\n"+caseKey(target.source(),target.originalStore())+"\n"+
                String.join("\n",items.stream().map(Item::canonical).toList()));
    }
    public static String caseKey(HrHandoffCustomerOriginRpc.CaseSource c,long store) {
        AuthzContract.require(c!=null && store>0);
        return digest(c.caseRef()+"\n"+c.company()+"\n"+c.outgoing()+"\n"+c.receiver()+"\n"+c.registeredDigest()+"\n"+store);
    }
    public record Pin(String id,PublicKey key) {
        public Pin { AuthzContract.require(id!=null && id.matches("[A-Za-z0-9._-]{1,96}") && key!=null); }
    }
    public record Item(String opaqueRef,String versionDigest) implements Serializable {
        public Item { AuthzContract.hash(opaqueRef); AuthzContract.hash(versionDigest); }
        String canonical() { return opaqueRef+":"+versionDigest; }
    }
    /** 空集合必须与该族的原生封闭范围/覆盖代号同签；缺族或缺实际覆盖不能构造为成功。 */
    public record FamilyCut(Family family,String coverageRevision,List<Item> items,List<HrHandoffStoreDraftJoin.Link> storeDraftLinks) implements Serializable {
        public FamilyCut(Family family,String coverageRevision,List<Item> items){
            this(family,coverageRevision,items,List.of());
        }
        public FamilyCut {
            AuthzContract.require(family!=null && items!=null);
            AuthzContract.hash(coverageRevision);
            String prior="";
            for (Item item:items) {
                AuthzContract.require(item!=null && prior.compareTo(item.opaqueRef())<0);
                prior=item.opaqueRef();
            }
            items=List.copyOf(items);
            // V1 的现有签发、持久归档与回放格式不变；V2 把跨域配对列表哈希放在原 coverageRevision 中。
            storeDraftLinks=storeDraftLinks==null?List.of():List.copyOf(storeDraftLinks);
            if(!storeDraftLinks.isEmpty()){
                if(family==Family.LISTING_APPOINTMENTS_AND_OTHER_WORK)
                    HrHandoffStoreDraftJoin.verifyCompletedCoverage(coverageRevision,items,storeDraftLinks);
                else HrHandoffStoreDraftJoin.verifyCoverage(family,coverageRevision,items,storeDraftLinks);
            }
        }
        String canonical() { return family.name()+":"+coverageRevision+":"+items.size()+"\n"
                +String.join("\n",items.stream().map(Item::canonical).toList()); }
    }
    public record SourceSeal(Domain domain,String caseKey,UUID nonce,List<FamilyCut> cuts,long issued,long expires,String keyId,String signature)
            implements Serializable {
        public SourceSeal {
            AuthzContract.require(domain!=null && nonce!=null && cuts!=null && !cuts.isEmpty() && cuts.size()<=Family.values().length);
            AuthzContract.hash(caseKey);
            AuthzContract.period(issued,expires,10);
            AuthzContract.signature(AuthzContract.ALGORITHM,keyId,signature);
            var expected=EnumSet.noneOf(Family.class);
            for (var f:Family.values()) if (f.domain()==domain) expected.add(f);
            int prior=-1;
            for (var f:cuts) {
                AuthzContract.require(f!=null && f.family().ordinal()>prior && expected.remove(f.family()));
                prior=f.family().ordinal();
            }
            AuthzContract.require(expected.isEmpty());
            cuts=List.copyOf(cuts);
        }
        public String stableDigest() { return sourceDigest(domain,caseKey,cuts); }
        public byte[] bytes() { return payload(stableDigest()+"\n"+nonce+"\n"+issued+"\n"+expires+"\n"+keyId); }
        public void verify(Domain expected,String actualCaseKey,UUID challenge,Pin pin,Instant now) {
            AuthzContract.check(expected==domain && caseKey.equals(actualCaseKey) && nonce.equals(challenge),AuthzErrorCode.PERMISSION_DENIED);
            requireSignature("source:"+purposeToken(domain),bytes(),issued,expires,keyId,signature,pin,now);
        }
    }
    /** 本域准备/执行重核使用与 SourceSeal 同一规范编码，局部读摘要不能冒用。 */
    public static String sourceDigest(Domain domain,String caseKey,List<FamilyCut> cuts) {
        return digest(domain.name()+"\n"+caseKey+"\n"+String.join("\n",cuts.stream().map(FamilyCut::canonical).toList()));
    }
    /** Auth 需核原入站会话与实时专项；actor 从实际验签请求读取，不接受提交原操作者或评审 ID。 */
    public record UserSeal(Action action,String target,UUID request,long actor,long recipientBroker,String originalRequestDigest,String previousStep,
            long issued,long expires,String keyId,String signature) implements Serializable {
        public UserSeal {
            AuthzContract.require(action!=null && request!=null && actor>0 &&
                    ((HrHandoffAuthorityRpc.requiresLiveDomains(action)||action==Action.RECIPIENT_STATUS_READ) ? recipientBroker>0 : recipientBroker==0));
            AuthzContract.hash(target); AuthzContract.hash(originalRequestDigest); AuthzContract.hash(previousStep);
            AuthzContract.period(issued,expires,10);
            AuthzContract.signature(AuthzContract.ALGORITHM,keyId,signature);
        }
        public byte[] bytes() { return payload(action.name()+"\n"+target+"\n"+request+"\n"+actor+"\n"+recipientBroker+"\n"+originalRequestDigest
                +"\n"+previousStep+"\n"+issued+"\n"+expires+"\n"+keyId); }
        public void verify(Action expected,Target current,UUID requestId,long actualActor,String requestDigest,String prior,Pin pin,Instant now) {
            AuthzContract.check(action==expected && target.equals(current.binding()) && request.equals(requestId) && actor==actualActor
                    && originalRequestDigest.equals(requestDigest) && previousStep.equals(prior),AuthzErrorCode.PERMISSION_DENIED);
            requireSignature("auth:"+purposeToken(action),bytes(),issued,expires,keyId,signature,pin,now);
        }
    }
    /** 域回执不是执行请求；PREPARED 不可见、不可被解释成已换经办。 */
    public record DomainReceipt(Domain domain,Effect effect,String target,String approvedDecision,String sourceDigest,UUID nonce,
            String receiptId,long issued,long expires,String keyId,String signature) implements Serializable {
        public DomainReceipt {
            AuthzContract.require(domain!=null && effect!=null && nonce!=null);
            AuthzContract.hash(target); AuthzContract.hash(approvedDecision); AuthzContract.hash(sourceDigest); AuthzContract.hash(receiptId);
            AuthzContract.period(issued,expires,10);
            AuthzContract.signature(AuthzContract.ALGORITHM,keyId,signature);
        }
        public byte[] bytes() { return payload(domain.name()+"\n"+effect.name()+"\n"+target+"\n"+approvedDecision+"\n"+sourceDigest
                +"\n"+nonce+"\n"+receiptId+"\n"+issued+"\n"+expires+"\n"+keyId); }
        public void verify(Domain expected,Effect stage,Target current,String approved,String cutoff,UUID challenge,Pin pin,Instant now) {
            AuthzContract.check(domain==expected && effect==stage && target.equals(current.binding()) && approvedDecision.equals(approved)
                    && sourceDigest.equals(cutoff) && nonce.equals(challenge),AuthzErrorCode.PERMISSION_DENIED);
            requireSignature("domain:"+purposeToken(domain)+":"+purposeToken(effect),bytes(),issued,expires,keyId,signature,pin,now);
        }
    }
    private static void requireSignature(String sub,byte[] bytes,long issued,long expires,String id,String signature,Pin pin,Instant now) {
        try {
            AuthzContract.check(now!=null && pin!=null && pin.id().equals(id) && signature!=null
                    && now.getEpochSecond()>=issued && now.getEpochSecond()<expires
                    && ServiceIdentityCrypto.verify(PURPOSE+sub,AuthzContract.ALGORITHM,bytes,ServiceIdentityCrypto.decodeSignature(signature),pin.key()),
                    AuthzErrorCode.PERMISSION_DENIED);
        } catch (IllegalArgumentException malformed) { throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }
    }
    public static String purposeToken(Enum<?> value) {
        return value.name().toLowerCase(java.util.Locale.ROOT).replace('_','-');
    }
    public static String digest(String s) { return AuthzCanonicalHash.bodyHash(payload(s)); }
    private static byte[] payload(String s) { return s.getBytes(StandardCharsets.US_ASCII); }
}
