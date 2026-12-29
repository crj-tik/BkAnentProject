package com.bkanent.common.sales;

import com.bkanent.common.authz.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.time.*;
import java.util.*;

/** Listing仅回签原月事实的聚合证明；没有交易/客户/地址/金额/经纪人明细，也没有可调用票据。 */
public final class ReviewListingSourceFacts {
    private ReviewListingSourceFacts(){}
    private static final String DOMAIN="bkanent:listing:review-source-summary:v1";
    public static final int CONTRACT_VERSION=1;
    public static final List<String> FACT_TYPES=List.of("SIGNING","TRANSFER_COMPLETION","COMMISSION_CONFIRMATION","COMMISSION_REFUND_CONFIRMATION");
    private static final ZoneId BEIJING=ZoneId.of("Asia/Shanghai");
    public record Summary(int contractVersion,int salesFactsVersion,int reportRuleVersion,String month,
            long periodStartMs,long periodEndMs,long company,long storeOrg,long storeBusiness,List<String> factTypes,
            String sourceRef,String sourceVersion,String sourceDigest,Integer matchedFactCount,List<String> unknownReasons,
            long observedAtMs,String scopeDigest,String proofDigest,String keyId,String signature) implements Serializable {
        public Summary{
            if(contractVersion!=CONTRACT_VERSION||salesFactsVersion!=SalesReportFacts.VERSION||reportRuleVersion!=SalesReportPeriodProof.RULE_VERSION
                    ||month==null||!month.matches("[1-9][0-9]{3}-(0[1-9]|1[0-2])")||company<1||storeOrg<1||storeBusiness<1
                    ||!FACT_TYPES.equals(factTypes)||observedAtMs<=0||periodStartMs!=start(month)||periodEndMs!=end(month)
                    ||!hash(sourceRef)||!hash(sourceVersion)||!hash(sourceDigest)||!hash(scopeDigest)||!hash(proofDigest)
                    ||unknownReasons==null||unknownReasons.size()>16||unknownReasons.stream().anyMatch(r->r==null||!r.matches("[A-Z][A-Z0-9_]{0,95}"))
                    ||!unknownReasons.equals(unknownReasons.stream().distinct().sorted().toList())
                    ||(unknownReasons.isEmpty()?(matchedFactCount==null||matchedFactCount<0||matchedFactCount>SalesReportFacts.MAX_FACTS):matchedFactCount!=null)
                    ||keyId==null||!keyId.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,95}"))throw invalid();
            factTypes=List.copyOf(factTypes);unknownReasons=List.copyOf(unknownReasons);
        }
        private byte[] payload(){
            var values=new ArrayList<Object>(Arrays.asList(DOMAIN,contractVersion,salesFactsVersion,reportRuleVersion,month,periodStartMs,periodEndMs,
                    company,storeOrg,storeBusiness,factTypes.size()));
            values.addAll(factTypes);values.addAll(Arrays.asList(sourceRef,sourceVersion,sourceDigest,matchedFactCount,unknownReasons.size()));
            values.addAll(unknownReasons);values.addAll(List.of(observedAtMs,scopeDigest,proofDigest,keyId));
            return SalesReportFacts.digest(values).getBytes(StandardCharsets.US_ASCII);
        }
        @Override public String toString(){return "ReviewListingSourceSummary[受限]";}
    }
    public static Summary issue(ReviewListingSourceScope.Receipt scope,CallerProof proof,SalesReportFacts.Reply raw,String keyId,PrivateKey key,Instant now){
        String month=scope.target().month();
        String expectedKey=SalesReportFacts.scopeKey(SalesReportScopeReceipt.Scope.STORE,scope.company(),scope.actor(),scope.storeOrg(),scope.storeBusiness(),List.of());
        if(raw==null||!month.equals(raw.month())||raw.projectionRef()!=null||!raw.matches(expectedKey,scope.digest()))throw invalid();
        // 同一组真实Listing source，只投影稳定摘要；原归属已由现行query冻结，禁止当前经办或门店猜测。
        var refs=new ArrayList<SalesReportPeriodProof.Ref>();
        for(var fact:raw.facts()){
            var sides=fact.sides();
            if(sides.isEmpty()||sides.stream().anyMatch(s->!s.provenanceKnown()||!Objects.equals(s.storeOrgId(),scope.storeOrg())
                    ||!Objects.equals(s.storeBusinessId(),scope.storeBusiness())))throw invalid();
            refs.add(new SalesReportPeriodProof.Ref(fact.dealId(),SalesReportPeriodProof.contributionHash(fact,sides,
                    SalesReportPeriodProof.inMonth(fact.signedAtMs(),month),SalesReportPeriodProof.inMonth(fact.completedAtMs(),month))));
        }
        refs.sort(Comparator.comparing(SalesReportPeriodProof.Ref::dealId));
        var reasons=raw.unknownReasons().stream().sorted().toList();
        String periodDigest=SalesReportPeriodProof.watermark(month,expectedKey,SalesReportPeriodProof.RULE_VERSION,refs,reasons);
        var unsigned=new Summary(CONTRACT_VERSION,SalesReportFacts.VERSION,SalesReportPeriodProof.RULE_VERSION,month,start(month),end(month),
                scope.company(),scope.storeOrg(),scope.storeBusiness(),FACT_TYPES,ReviewListingSourceScope.sourceIdentity(scope),raw.sourceWatermark(),
                periodDigest,reasons.isEmpty()?raw.facts().size():null,reasons,raw.observedAtMs(),scope.digest(),proofDigest(proof),keyId,null);
        bound(unsigned,scope,proof,now);
        return new Summary(unsigned.contractVersion,unsigned.salesFactsVersion,unsigned.reportRuleVersion,unsigned.month,unsigned.periodStartMs,unsigned.periodEndMs,
                unsigned.company,unsigned.storeOrg,unsigned.storeBusiness,unsigned.factTypes,unsigned.sourceRef,unsigned.sourceVersion,unsigned.sourceDigest,
                unsigned.matchedFactCount,unsigned.unknownReasons,unsigned.observedAtMs,unsigned.scopeDigest,unsigned.proofDigest,keyId,
                ServiceIdentityCrypto.encodeSignature(ServiceIdentityCrypto.sign(DOMAIN,AuthzContract.ALGORITHM,unsigned.payload(),key)));
    }
    public static void verify(Summary summary,ReviewListingSourceScope.Receipt scope,CallerProof proof,Map<String,PublicKey> keys,Instant now){
        bound(summary,scope,proof,now);
        var key=keys.get(summary.keyId());
        if(key==null||summary.signature()==null||!ServiceIdentityCrypto.verify(DOMAIN,AuthzContract.ALGORITHM,summary.payload(),
                ServiceIdentityCrypto.decodeSignature(summary.signature()),key))throw invalid();
    }
    private static void bound(Summary s,ReviewListingSourceScope.Receipt scope,CallerProof proof,Instant now){
        if(s==null||scope==null||proof==null||now==null||!scope.target().month().equals(s.month())||scope.company()!=s.company()
                ||scope.storeOrg()!=s.storeOrg()||scope.storeBusiness()!=s.storeBusiness()
                ||!ReviewListingSourceScope.sourceIdentity(scope).equals(s.sourceRef())||!scope.digest().equals(s.scopeDigest())
                ||!ReviewListingSourceScope.CALLER.equals(proof.callerService())||!ReviewListingSourceScope.LISTING.equals(proof.audience())
                ||ReviewListingSourceScope.READ!=proof.operation()||!scope.digest().equals(proof.requestHash())||!proofDigest(proof).equals(s.proofDigest())
                ||s.observedAtMs()/1000<scope.issuedAtEpochSecond()||s.observedAtMs()/1000<proof.issuedAtEpochSecond()
                ||s.observedAtMs()/1000>=Math.min(scope.expiresAtEpochSecond(),proof.expiresAtEpochSecond())
                ||s.observedAtMs()>now.toEpochMilli()+2000||now.getEpochSecond()>=Math.min(scope.expiresAtEpochSecond(),proof.expiresAtEpochSecond()))throw invalid();
    }
    private static String proofDigest(CallerProof proof){return SalesReportFacts.digest(List.of(proof.requestId(),proof.requestHash(),proof.signature()));}
    private static long start(String month){return YearMonth.parse(month).atDay(1).atStartOfDay(BEIJING).toInstant().toEpochMilli();}
    private static long end(String month){return YearMonth.parse(month).plusMonths(1).atDay(1).atStartOfDay(BEIJING).toInstant().toEpochMilli();}
    private static boolean hash(String v){return v!=null&&v.matches("[a-f0-9]{64}");}
    private static AuthzException invalid(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
}
