package com.bkanent.listing.service;
import com.bkanent.common.authz.*;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.*;
/** 只查既有实退；不是支付、财务写入或银行到账证明。 */
public interface ListingCommissionRefundVerification {
    enum SourceKind { ISOLATED_SIMULATION, EXTERNAL_READ_ONLY }
    SourceKind sourceKind();
    Receipt query(Query query);
    long MAX_VALID_MS=10_000L;
    record Query(String commissionId,long listingId,String dealId,String feeSide,long companyId,long commissionVersion,String commissionDataHash,
        String refundRequestId,long refundVersion,String refundRequestHash,String refundId,String refundDataHash,String amountYuan,long refundedAtMs,
        String evidenceRef,String confirmationRequestHash) {
        public String requestHash(){return digest("refund-query:v1",commissionId,listingId,dealId,feeSide,companyId,commissionVersion,commissionDataHash,
            refundRequestId,refundVersion,refundRequestHash,refundId,refundDataHash,amountYuan,refundedAtMs,evidenceRef,confirmationRequestHash);}
        @Override public String toString(){return "RefundVerificationQuery[受限]";}
    }
    record Receipt(Query query,String verificationId,SourceKind sourceKind,String source,String status,String requestHash,String sourceReceiptHash,long verifiedAtMs,long validUntilMs){
        @Override public String toString(){return "RefundVerificationReceipt[受限]";}
    }
    static void require(Receipt r,Query q,SourceKind kind,long start,long now){
        if(r==null||kind==null||r.sourceKind()!=kind||!Objects.equals(q,r.query())||!uuid(r.verificationId())||
            r.source()==null||!r.source().matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,95}")||!"VERIFIED".equals(r.status())||
            !q.requestHash().equals(r.requestHash())||r.sourceReceiptHash()==null||!r.sourceReceiptHash().matches("[a-f0-9]{64}")||
            r.verifiedAtMs()<start||r.verifiedAtMs()<q.refundedAtMs()||r.verifiedAtMs()>now||r.validUntilMs()<=now||
            r.validUntilMs()-r.verifiedAtMs()>MAX_VALID_MS)throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
    }
    static String auditHash(Receipt r){return digest("refund-verification-audit:v1",r.query().requestHash(),r.verificationId(),r.sourceKind(),r.source(),r.status(),
        r.requestHash(),r.sourceReceiptHash(),r.verifiedAtMs(),r.validUntilMs());}
    private static boolean uuid(String id){try{return id!=null&&UUID.fromString(id).toString().equals(id);}catch(IllegalArgumentException e){return false;}}
    private static String digest(Object... values){return AuthzCanonicalHash.bodyHash(Arrays.stream(values).map(v->Objects.toString(v,"")).map(s->s.length()+":"+s).collect(java.util.stream.Collectors.joining()).getBytes(StandardCharsets.UTF_8));}
    /** 明确隔离模拟，不代表真实银行到账。 */
    final class IsolatedSimulation implements ListingCommissionRefundVerification {
        private final Clock clock;
        public IsolatedSimulation(Clock clock){this.clock=Objects.requireNonNull(clock);}
        public SourceKind sourceKind(){return SourceKind.ISOLATED_SIMULATION;}
        public Receipt query(Query q){long now=clock.millis();String id=UUID.randomUUID().toString(),hash=q.requestHash();
            return new Receipt(q,id,sourceKind(),"listing-refund-isolated-simulation-v1","VERIFIED",hash,digest("simulated-not-payment",id,hash,now),now,now+MAX_VALID_MS);}
    }
}
