package com.bkanent.common.sales;

import java.io.Serializable;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.time.Instant;
import java.math.BigDecimal;
import com.bkanent.common.authz.SalesReportScopeReceipt;
import com.bkanent.common.security.ServiceIdentityCrypto;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

/** 平台经营的 Listing 受限事实契约：不含客户、原件、地址、审批正文或可调用凭证。 */
public final class SalesReportFacts {
    private SalesReportFacts(){}
    public static final int VERSION=2;
    private static final String REPLY_DOMAIN="listing-sales-report-reply-v2";
    public static final int MAX_FACTS=10_000;
    /** 仅最终已实际确认退款的不可变引用；不含退款申请理由、凭证或对象存储地址。 */
    public record RefundRef(String refundId,String confirmationRef,long refundVersion,String amountYuan,long confirmedAtMs) implements Serializable {
        public RefundRef {
            uuid(refundId);uuid(confirmationRef);
            if(refundVersion<1||confirmedAtMs<=0||!money(amountYuan)||new BigDecimal(amountYuan).signum()<=0)throw invalid();
        }
    }
    public record Side(String feeSide,Long originalActor,Long originalBroker,Long storeOrgId,Long storeBusinessId,
            String commissionStatus,String commissionId,Long commissionVersion,String confirmedAmountYuan,
            Long confirmedAtMs,String confirmationRef,String commissionDataHash,boolean provenanceKnown,List<RefundRef> confirmedRefundRefs) implements Serializable {
        public Side {
            if(confirmedRefundRefs==null)throw invalid(); // 新签名协议不允许缺省旧协议的退款字段。
            confirmedRefundRefs=confirmedRefundRefs.stream().sorted(Comparator.comparing(RefundRef::confirmationRef)).toList();
            if(confirmedRefundRefs.stream().map(RefundRef::refundId).distinct().count()!=confirmedRefundRefs.size()
                    ||confirmedRefundRefs.stream().map(RefundRef::confirmationRef).distinct().count()!=confirmedRefundRefs.size())throw invalid();
            if(feeSide!=null&&!Set.of("BUYER","SELLER").contains(feeSide))throw invalid();
            if(!Set.of("NOT_COMPLETED","SOURCE_UNKNOWN","PENDING_BROKER_CONFIRMATION","PENDING_ISSUE_REVIEW","VOIDED_UNCONFIRMED","CONFIRMED")
                    .contains(commissionStatus))throw invalid();
            if(provenanceKnown&&(feeSide==null||!positive(originalActor)||!positive(originalBroker)||!positive(storeOrgId)||!positive(storeBusinessId)))throw invalid();
            if(commissionId!=null)uuid(commissionId);
            if(commissionId!=null&&(!positive(commissionVersion)||!hash(commissionDataHash)))throw invalid();
            if("CONFIRMED".equals(commissionStatus)){
                if(!money(confirmedAmountYuan)||!positive(confirmedAtMs)||commissionId==null)throw invalid();
                uuid(confirmationRef);
                if(confirmedRefundRefs.stream().anyMatch(r->r.confirmedAtMs()<confirmedAtMs)
                        ||refundAmount(confirmedRefundRefs).compareTo(new BigDecimal(confirmedAmountYuan))>0)throw invalid();
            } else if(confirmedAmountYuan!=null||confirmedAtMs!=null||confirmationRef!=null||!confirmedRefundRefs.isEmpty())throw invalid();
        }
        public BigDecimal confirmedRefundAmount(){return refundAmount(confirmedRefundRefs);}
    }
    private static BigDecimal refundAmount(List<RefundRef> refunds) {
        return refunds.stream().map(r->new BigDecimal(r.amountYuan())).reduce(BigDecimal.ZERO.setScale(2),BigDecimal::add);
    }

    public record Fact(String dealId,long listingId,long registrationRevision,long factsRevision,Long signedAtMs,
            String contractAmountYuan,String status,String endKind,String endRef,Long endAtMs,String completionRef,
            Long completedAtMs,boolean completionVoided,List<Side> sides,boolean provenanceKnown,
            boolean signingFactKnown,boolean completionFactKnown,String factHash) implements Serializable {
        public Fact {
            uuid(dealId);
            if(listingId<=0||registrationRevision<1||factsRevision<1||factsRevision>registrationRevision
                    ||status==null||!Set.of("NONE","CANCELLED","TERMINATED","VOIDED","SOURCE_UNKNOWN").contains(endKind))throw invalid();
            sides=List.copyOf(sides);
            if(sides.size()>2||sides.stream().map(s->Objects.toString(s.feeSide(),"UNKNOWN")).distinct().count()!=sides.size())throw invalid();
            var refunds=sides.stream().flatMap(s->s.confirmedRefundRefs().stream()).toList();
            if(refunds.stream().map(RefundRef::refundId).distinct().count()!=refunds.size()
                    ||refunds.stream().map(RefundRef::confirmationRef).distinct().count()!=refunds.size())throw invalid();
            if(signingFactKnown&&(!positive(signedAtMs)||"SOURCE_UNKNOWN".equals(endKind)))throw invalid();
            if(contractAmountYuan!=null&&!money(contractAmountYuan))throw invalid();
            if(completionRef!=null)uuid(completionRef);
            if(completionFactKnown&&completionRef!=null&&!positive(completedAtMs))throw invalid();
            if(endRef!=null)uuid(endRef);
            if(Set.of("CANCELLED","TERMINATED","VOIDED").contains(endKind)&&(endRef==null||!positive(endAtMs)))throw invalid();
            if(completionVoided&&!"VOIDED".equals(endKind))throw invalid();
            if(factHash!=null&&!hash(factHash))throw invalid();
        }
        public Fact sealed(){
            return new Fact(dealId,listingId,registrationRevision,factsRevision,signedAtMs,contractAmountYuan,status,endKind,endRef,endAtMs,
                    completionRef,completedAtMs,completionVoided,sides,provenanceKnown,signingFactKnown,completionFactKnown,digestFact(this));
        }
    }

    public record Reply(int contractVersion,String month,String scopeKey,String scopeReceiptDigest,List<Fact> facts,
            long observedAtMs,String sourceWatermark,boolean complete,List<String> unknownReasons,String keyId,String signature,String projectionRef) implements Serializable {
        public Reply {
            if(contractVersion!=VERSION||month==null||!month.matches("[0-9]{4}-(0[1-9]|1[0-2])")
                    ||!hash(scopeKey)||!hash(scopeReceiptDigest)||!hash(sourceWatermark)||observedAtMs<=0||!complete)throw invalid();
            facts=List.copyOf(facts);unknownReasons=List.copyOf(unknownReasons);
            if(projectionRef!=null)uuid(projectionRef);
            var refunds=facts.stream().flatMap(f->f.sides().stream()).flatMap(s->s.confirmedRefundRefs().stream()).toList();
            if(refunds.stream().map(RefundRef::refundId).distinct().count()!=refunds.size()
                    ||refunds.stream().map(RefundRef::confirmationRef).distinct().count()!=refunds.size())throw invalid();
            if(facts.size()>MAX_FACTS||facts.stream().map(Fact::dealId).distinct().count()!=facts.size()
                    ||unknownReasons.size()>16||unknownReasons.stream().anyMatch(r->r==null||!r.matches("[A-Z][A-Z0-9_]{0,95}"))
                    ||unknownReasons.stream().distinct().count()!=unknownReasons.size()
                    ||(keyId==null)!=(signature==null)||keyId!=null&&!keyId.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,95}"))throw invalid();
        }
        public Reply(int contractVersion,String month,String scopeKey,String scopeReceiptDigest,List<Fact> facts,long observedAtMs,String sourceWatermark,boolean complete,List<String> unknownReasons,String keyId,String signature){
            this(contractVersion,month,scopeKey,scopeReceiptDigest,facts,observedAtMs,sourceWatermark,complete,unknownReasons,keyId,signature,null);
        }
        public Reply registered(String ref){return new Reply(contractVersion,month,scopeKey,scopeReceiptDigest,facts,observedAtMs,sourceWatermark,complete,unknownReasons,null,null,ref);}
        /** 仅接受本次真实短票对应的完整且确定性摘要一致的事实集合。 */
        public boolean matches(String expectedScopeKey,String expectedReceiptDigest) {
            return scopeKey.equals(expectedScopeKey)&&scopeReceiptDigest.equals(expectedReceiptDigest)
                    &&facts.stream().allMatch(f->Objects.equals(f.factHash(),digestFact(f)))
                    &&sourceWatermark.equals(watermark(month,scopeKey,facts,unknownReasons));
        }
    }

    public static Reply complete(String month,String scopeKey,String scopeReceiptDigest,List<Fact> raw,long observedAtMs,List<String> reasons) {
        var facts=raw.stream().map(Fact::sealed).sorted(Comparator.comparing(Fact::dealId)).toList();
        var coverage=reasons.stream().distinct().sorted().toList();
        return new Reply(VERSION,month,scopeKey,scopeReceiptDigest,facts,observedAtMs,watermark(month,scopeKey,facts,coverage),true,coverage,null,null);
    }

    /** 稳定报告范围与请求短票分离，同门店不同有权经理使用同一事实水位。 */
    public static String scopeKey(SalesReportScopeReceipt s){
        return scopeKey(s.target().scope(),s.company(),s.actor(),s.storeOrg(),s.storeBusiness(),s.members());
    }
    public static String scopeKey(SalesReportScopeReceipt.Scope scope,long company,long actor,Long org,Long store,List<SalesReportScopeReceipt.Member> members){
        var parts=new ArrayList<Object>(List.of("listing-sales-scope:v1",scope.name(),company));
        switch(scope){
            case PERSONAL -> parts.addAll(Arrays.asList(actor,org,store));
            case STORE -> parts.addAll(Arrays.asList(org,store));
            case RANKING_STORE -> {
                parts.addAll(Arrays.asList(org,store,members.size()));
                for(var member:members.stream().sorted(Comparator.comparingLong(SalesReportScopeReceipt.Member::userId)).toList()){
                    parts.add(member.userId());
                }
            }
            case COMPANY -> { }
        }
        return digest(parts);
    }
    private static byte[] responsePayload(Reply r,String keyId){
        return digest(List.of("listing-sales-reply:v2",r.contractVersion(),r.month(),r.scopeKey(),r.scopeReceiptDigest(),
                r.sourceWatermark(),r.observedAtMs(),r.complete(),keyId,Objects.toString(r.projectionRef(),"-"))).getBytes(StandardCharsets.US_ASCII);
    }
    public static Reply sign(Reply r,String keyId,PrivateKey key){
        if(!r.matches(r.scopeKey(),r.scopeReceiptDigest())||keyId==null||key==null)throw invalid();
        var signature=ServiceIdentityCrypto.encodeSignature(ServiceIdentityCrypto.sign(REPLY_DOMAIN,
                ServiceIdentityCrypto.ED25519,responsePayload(r,keyId),key));
        return new Reply(r.contractVersion(),r.month(),r.scopeKey(),r.scopeReceiptDigest(),r.facts(),r.observedAtMs(),
                r.sourceWatermark(),r.complete(),r.unknownReasons(),keyId,signature,r.projectionRef());
    }
    /** Platform 只信独立 Listing 公钥且本次 Auth 范围短票内生成的结果。 */
    public static void verify(Reply r,SalesReportScopeReceipt scope,Map<String,PublicKey> listingKeys,Instant now){
        if(r==null||scope==null||listingKeys==null||now==null||r.keyId()==null||r.signature()==null
                ||!r.month().equals(scope.target().month())||!r.matches(scopeKey(scope),scope.digest())
                ||now.getEpochSecond()>=scope.expiresAtEpochSecond()
                ||r.observedAtMs()/1000<scope.issuedAtEpochSecond()
                ||r.observedAtMs()/1000>=scope.expiresAtEpochSecond()
                ||r.observedAtMs()>now.toEpochMilli()+2000
                ||!ServiceIdentityCrypto.verify(REPLY_DOMAIN,ServiceIdentityCrypto.ED25519,
                    responsePayload(r,r.keyId()),ServiceIdentityCrypto.decodeSignature(r.signature()),listingKeys.get(r.keyId())))throw invalid();
    }

    public static String projectionRequestHash(String ref){uuid(ref);return digest(List.of("listing-sales-projection-request:v1",ref));}
    public static String projectionProofHash(com.bkanent.common.authz.CallerProof proof){
        return digest(List.of("listing-sales-projection-proof:v1",proof.requestId(),proof.requestHash(),proof.signature()));
    }
    public static void verifyRegistered(Reply r,String ref,String scopeKey,String month,com.bkanent.common.authz.CallerProof proof,
            Map<String,PublicKey> listingKeys,Instant now){
        if(r==null||proof==null||proof.operation()!=com.bkanent.common.authz.AuthzRpcOperation.READ_LISTING_SALES_REPORT_PROJECTION
                ||!"platform-operations-service".equals(proof.callerService())||!"listing-master-service".equals(proof.audience())
                ||!"platform-sales-report-current".equals(proof.keyId())||now.getEpochSecond()<proof.issuedAtEpochSecond()||!Objects.equals(r.projectionRef(),ref)||!Objects.equals(r.month(),month)
                ||!projectionRequestHash(ref).equals(proof.requestHash())||!r.matches(scopeKey,projectionProofHash(proof))
                ||r.keyId()==null||r.signature()==null||now.getEpochSecond()>=proof.expiresAtEpochSecond()
                ||r.observedAtMs()/1000<proof.issuedAtEpochSecond()||r.observedAtMs()/1000>=proof.expiresAtEpochSecond()
                ||r.observedAtMs()>now.toEpochMilli()+2000||!ServiceIdentityCrypto.verify(REPLY_DOMAIN,ServiceIdentityCrypto.ED25519,
                responsePayload(r,r.keyId()),ServiceIdentityCrypto.decodeSignature(r.signature()),listingKeys.get(r.keyId())))throw invalid();
    }

    public static String digestFact(Fact f) {
        var parts=new ArrayList<Object>(Arrays.asList("listing-sales-fact:v2",f.dealId(),f.listingId(),f.registrationRevision(),f.factsRevision(),
                f.signedAtMs(),f.contractAmountYuan(),f.status(),f.endKind(),f.endRef(),f.endAtMs(),f.completionRef(),f.completedAtMs(),
                f.completionVoided(),f.provenanceKnown(),f.signingFactKnown(),f.completionFactKnown(),f.sides().size()));
        for(Side side:f.sides().stream().sorted(Comparator.comparing(s->Objects.toString(s.feeSide(),"UNKNOWN"))).toList()){
            parts.addAll(Arrays.asList(side.feeSide(),side.originalActor(),side.originalBroker(),side.storeOrgId(),side.storeBusinessId(),
                    side.commissionStatus(),side.commissionId(),side.commissionVersion(),side.confirmedAmountYuan(),side.confirmedAtMs(),side.confirmationRef(),
                    side.commissionDataHash(),side.provenanceKnown(),side.confirmedRefundRefs().size()));
            for(var refund:side.confirmedRefundRefs())parts.addAll(List.of(refund.refundId(),refund.confirmationRef(),refund.refundVersion(),
                    refund.amountYuan(),refund.confirmedAtMs()));
        }
        return digest(parts);
    }

    public static String watermark(String month,String scopeKey,List<Fact> facts,List<String> reasons) {
        var parts=new ArrayList<Object>(List.of("listing-sales-watermark:v2",month,scopeKey,facts.size()));
        for(Fact f:facts.stream().sorted(Comparator.comparing(Fact::dealId)).toList()){
            parts.add(f.dealId());parts.add(f.factHash());
        }
        parts.add(reasons.size());parts.addAll(reasons.stream().sorted().toList());return digest(parts);
    }

    public static String digest(List<?> fields){
        try{
            var d=MessageDigest.getInstance("SHA-256");
            for(Object field:fields){
                if(field==null){d.update(ByteBuffer.allocate(4).putInt(-1).array());continue;}
                byte[] bytes=String.valueOf(field).getBytes(StandardCharsets.UTF_8);
                d.update(ByteBuffer.allocate(4).putInt(bytes.length).array());d.update(bytes);
            }
            return HexFormat.of().formatHex(d.digest());
        }catch(java.security.NoSuchAlgorithmException failure){throw new IllegalStateException(failure);}
    }
    private static boolean positive(Long x){return x!=null&&x>0;}
    private static boolean money(String s){return s!=null&&s.length()<=32&&s.matches("(?:0|[1-9][0-9]*)\\.[0-9]{2}");}
    private static boolean hash(String s){return s!=null&&s.matches("[a-f0-9]{64}");}
    private static void uuid(String x){try{if(x==null||!UUID.fromString(x).toString().equals(x))throw invalid();}catch(RuntimeException fail){throw invalid();}}
    private static IllegalArgumentException invalid(){return new IllegalArgumentException("Invalid sales facts");}
}
