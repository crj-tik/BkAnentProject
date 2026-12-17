package com.bkanent.common.authz;

import com.bkanent.common.security.ServiceIdentityCrypto;
import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** 唯一用途：生成同案双方可读的脱敏未结问询部分，不表示签收、审核或归属生效。 */
public final class MarketingHandoffFirstView {
    private static final String DOMAIN="bkanent:handoff:participant-first-view:v1:";
    private static final String PURPOSE="HandoffParticipantFirstViewCustomerInquiry";
    private MarketingHandoffFirstView() { }

    public record Scope(UUID caseRef,UUID authEvent,long company,long outgoing,long receiver,long assigner,long dutyVerifier,
                        long originalStore,long originalMembership,long storeBusiness,long storeMapping,long archiveDepartment,
                        long assignmentVersion,long dutyVersion,long archiveVersion,String anchorHash,String archiveHash) implements Serializable {
        public Scope {
            AuthzContract.require(caseRef!=null && authEvent!=null && !caseRef.equals(authEvent) && company>0 && outgoing>0
                    && receiver>0 && outgoing!=receiver && assigner>0 && assigner!=receiver && dutyVerifier>0 && dutyVerifier!=receiver
                    && originalStore>0 && originalMembership>0 && storeBusiness>0 && storeMapping>0 && archiveDepartment>0
                    && archiveDepartment!=originalStore && assignmentVersion>0 && dutyVersion>0 && archiveVersion>0);
            AuthzContract.hash(anchorHash); AuthzContract.hash(archiveHash);
        }
        public String digest() { return hash(join(PURPOSE,caseRef,authEvent,company,outgoing,receiver,assigner,dutyVerifier,
                originalStore,originalMembership,storeBusiness,storeMapping,archiveDepartment,assignmentVersion,dutyVersion,
                archiveVersion,anchorHash,archiveHash)); }
        @Override public String toString() { return "FirstViewScope[受限]"; }
    }
    public record Offer(Scope scope,String adminIngressHash,UUID challenge,long issued,long expires,String keyId,String signature) implements Serializable {
        public Offer {
            Objects.requireNonNull(scope); Objects.requireNonNull(challenge);
            AuthzContract.hash(adminIngressHash);
            AuthzContract.period(issued,expires,15); AuthzContract.signature(AuthzContract.ALGORITHM,keyId,signature);
        }
        private String body() { return join(PURPOSE,scope.digest(),adminIngressHash,challenge,issued,expires,keyId); }
        private String digest() { return hash(join(body(),signature)); }
        @Override public String toString() { return "FirstViewOffer[受限]"; }
    }
    public record Permit(String offerHash,UUID challenge,long issued,long expires,String keyId,String signature) implements Serializable {
        public Permit {
            AuthzContract.hash(offerHash); Objects.requireNonNull(challenge);
            AuthzContract.period(issued,expires,5); AuthzContract.signature(AuthzContract.ALGORITHM,keyId,signature);
        }
        private String body() { return join(PURPOSE,offerHash,challenge,issued,expires,keyId); }
        private String digest() { return hash(join(body(),signature)); }
        @Override public String toString() { return "FirstViewPermit[受限]"; }
    }
    public record Key(String id,PublicKey key) {
        public Key { Objects.requireNonNull(key); AuthzContract.signature(AuthzContract.ALGORITHM,id,null); }
    }
    public record Trust(Key marketing,Key auth,Key customer) {
        public Trust {
            Objects.requireNonNull(marketing); Objects.requireNonNull(auth); Objects.requireNonNull(customer);
            AuthzContract.require(List.of(marketing.key(),auth.key(),customer.key()).stream().distinct().count()==3
                    && List.of(marketing.id(),auth.id(),customer.id()).stream().distinct().count()==3);
        }
    }
    public record Live(String permitHash,UUID challenge,long checkedAt,String keyId,String signature) implements Serializable {
        public Live {
            AuthzContract.hash(permitHash); Objects.requireNonNull(challenge);
            AuthzContract.require(checkedAt>0); AuthzContract.signature(AuthzContract.ALGORITHM,keyId,signature);
        }
        private String body() { return join(PURPOSE,permitHash,challenge,checkedAt,keyId); }
        @Override public String toString() { return "FirstViewLive[受限]"; }
    }
    public record LivePair(Live marketing,Live auth) implements Serializable { }

    public enum Coverage { POSITIVE_INQUIRIES_ONLY, PROVEN_EMPTY_INQUIRIES_ONLY }
    public record Proof(String permitHash,String scopeHash,Coverage coverage,List<ListingDraftItemsEvidence.Item> items,
                        long issued,String keyId,String signature) implements Serializable {
        public Proof {
            AuthzContract.hash(permitHash); AuthzContract.hash(scopeHash);
            AuthzContract.signature(AuthzContract.ALGORITHM,keyId,signature);
            AuthzContract.require(coverage!=null && items!=null && items.size()<=64 && issued>0
                    && (items.isEmpty()==(coverage==Coverage.PROVEN_EMPTY_INQUIRIES_ONLY)));
            items=List.copyOf(items);
            String prev="";
            for (var item:items) {
                AuthzContract.require(prev.compareTo(item.opaqueRef())<0);
                prev=item.opaqueRef();
            }
        }
        private String body() {
            return join(PURPOSE,permitHash,scopeHash,coverage,issued,keyId,String.join("\n",
                    items.stream().map(i->i.opaqueRef()+":"+i.versionDigest()).toList()));
        }
        @Override public String toString() { return "FirstViewProof[受限]"; }
    }

    /** 只能由站内登记成功并重核现行案版的 Marketing 调用，不把录入权限变成普通查阅。 */
    public static Offer offer(Scope scope,String adminIngressHash,Instant now,long adminDeadline,String id,PrivateKey key) {
        long t=now.getEpochSecond(), end=Math.min(t+15,adminDeadline);
        current(t,end,t);
        var offer=new Offer(scope,adminIngressHash,UUID.randomUUID(),t,end,id,null);
        return new Offer(scope,adminIngressHash,offer.challenge(),t,end,id,sign("marketing-offer",offer.body(),key));
    }
    public static void verifyOffer(Offer offer,Key marketing,Instant now) {
        check(offer!=null && valid("marketing-offer",offer.body(),offer.signature(),offer.keyId(),marketing));
        current(offer.issued(),offer.expires(),now.getEpochSecond());
    }

    /** Auth 发行前必须独立验证真实原任职、事件、登记管理员和接手现行身份；本方法只负责签名。 */
    public static Permit permit(Offer offer,Key marketing,Instant now,long authorizationDeadline,String id,PrivateKey key) {
        verifyOffer(offer,marketing,now);
        check(!marketing.id().equals(id));
        long t=now.getEpochSecond(), end=Math.min(Math.min(t+5,offer.expires()),authorizationDeadline);
        current(t,end,t);
        var p=new Permit(offer.digest(),UUID.randomUUID(),t,end,id,null);
        return new Permit(p.offerHash(),p.challenge(),t,end,id,sign("auth-customer-inquiry-only",p.body(),key));
    }
    public static Scope verify(Offer offer,Permit permit,Trust trust,Instant now) {
        verifyOffer(offer,trust.marketing(),now);
        check(permit!=null && permit.offerHash().equals(offer.digest()) && permit.issued()>=offer.issued()
                && permit.expires()<=offer.expires() && !permit.challenge().equals(offer.challenge())
                && valid("auth-customer-inquiry-only",permit.body(),permit.signature(),permit.keyId(),trust.auth()));
        current(permit.issued(),permit.expires(),now.getEpochSecond());
        return offer.scope();
    }
    public static Live attestMarketing(Permit p,UUID challenge,Instant now,String id,PrivateKey key) {
        return live("marketing-live",p,challenge,now,id,key);
    }
    public static Live attestAuth(Permit p,UUID challenge,Instant now,String id,PrivateKey key) {
        return live("auth-live",p,challenge,now,id,key);
    }
    private static Live live(String domain,Permit p,UUID challenge,Instant now,String id,PrivateKey key) {
        long t=now.getEpochSecond();
        current(p.issued(),p.expires(),t);
        var l=new Live(p.digest(),challenge,t,id,null);
        return new Live(l.permitHash(),challenge,t,id,sign(domain,l.body(),key));
    }
    public static void verifyLive(Permit p,UUID challenge,LivePair pair,Trust trust,Instant now) {
        long t=now.getEpochSecond();
        current(p.issued(),p.expires(),t);
        check(challenge!=null && pair!=null && !challenge.equals(p.challenge()));
        checkLive("marketing-live",p,challenge,pair.marketing(),trust.marketing(),t);
        checkLive("auth-live",p,challenge,pair.auth(),trust.auth(),t);
    }
    private static void checkLive(String domain,Permit p,UUID challenge,Live live,Key key,long now) {
        check(live!=null && p.digest().equals(live.permitHash()) && challenge.equals(live.challenge())
                && live.checkedAt()>=p.issued() && live.checkedAt()<=now && live.checkedAt()>=now-1
                && valid(domain,live.body(),live.signature(),live.keyId(),key));
    }

    /** 仅 Customer 私钥能把真实咨询号映射为同案同版本稳定摘要；不返回或传递原咨询号。 */
    public static String opaque(Scope scope,long inquiry,String id,PrivateKey key) {
        AuthzContract.require(inquiry>0);
        return hash(sign("customer-opaque-item",join(PURPOSE,scope.digest(),inquiry,id),key));
    }
    public static Proof prove(Offer offer,Permit p,List<ListingDraftItemsEvidence.Item> items,Trust trust,Instant now,PrivateKey key) {
        verify(offer,p,trust,now);
        var coverage=items.isEmpty()?Coverage.PROVEN_EMPTY_INQUIRIES_ONLY:Coverage.POSITIVE_INQUIRIES_ONLY;
        var proof=new Proof(p.digest(),offer.scope().digest(),coverage,items,now.getEpochSecond(),trust.customer().id(),null);
        return new Proof(proof.permitHash(),proof.scopeHash(),coverage,items,proof.issued(),proof.keyId(),sign("customer-items",proof.body(),key));
    }
    public static Proof verifyProof(Offer offer,Permit p,Proof proof,Trust trust,Instant now) {
        verify(offer,p,trust,now);
        check(proof!=null && p.digest().equals(proof.permitHash()) && offer.scope().digest().equals(proof.scopeHash())
                && proof.issued()>=p.issued() && proof.issued()<=now.getEpochSecond() && proof.issued()<p.expires()
                && valid("customer-items",proof.body(),proof.signature(),proof.keyId(),trust.customer()));
        return proof;
    }
    private static void current(long from,long end,long t) {
        if (from>t || t>=end) throw new AuthzException(AuthzErrorCode.EXPIRED);
    }
    private static String sign(String part,String body,PrivateKey key) {
        return ServiceIdentityCrypto.encodeSignature(ServiceIdentityCrypto.sign(DOMAIN+part,AuthzContract.ALGORITHM,bytes(body),key));
    }
    private static boolean valid(String part,String body,String signature,String id,Key key) {
        return signature!=null && key.id().equals(id) && ServiceIdentityCrypto.verify(DOMAIN+part,AuthzContract.ALGORITHM,
                bytes(body),ServiceIdentityCrypto.decodeSignature(signature),key.key());
    }
    private static String join(Object... pieces) {
        return String.join("\n",java.util.Arrays.stream(pieces).map(Objects::toString).toList());
    }
    private static byte[] bytes(String value) { return value.getBytes(StandardCharsets.US_ASCII); }
    private static String hash(String value) { return AuthzCanonicalHash.bodyHash(bytes(value)); }
    private static void check(boolean ok) { AuthzContract.check(ok,AuthzErrorCode.PERMISSION_DENIED); }
}
