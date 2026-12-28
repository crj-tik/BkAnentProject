package com.bkanent.common.authz;

import com.bkanent.common.security.ServiceIdentityCrypto;
import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.time.Instant;
import java.util.*;

/** 新销售月报只消费 Auth 当前可信范围；冻结原店用于业绩，不代替当前权限。 */
public record SalesReportScopeReceipt(Target target,long actor,long company,Long broker,Long storeOrg,Long storeBusiness,
        List<Member> members,long permissionRevision,long credentialEpoch,String requestHash,String proofHash,String keyId,
        long issuedAtEpochSecond,long expiresAtEpochSecond,String signature) implements Serializable {
    public static final String CALLER="platform-operations-service";
    public static final String LISTING="listing-master-service";
    public static final AuthzRpcOperation RPC=AuthzRpcOperation.CHECK_SALES_REPORT_SCOPE;
    public static final String OWN="business.sales.report.read.own",STORE="business.sales.report.read.store",
            ALL="business.sales.report.read.all",RANK="business.sales.ranking.read.store";
    private static final String DOMAIN="bkanent:auth:platform-sales-report-scope:v1";
    private static final int MAX_SECONDS=5;
    public enum Scope { PERSONAL, STORE, COMPANY, RANKING_STORE }
    public record Target(String month,Scope scope) implements Serializable {
        public Target {
            AuthzContract.require(month!=null&&month.matches("[1-9][0-9]{3}-(0[1-9]|1[0-2])")&&scope!=null);
        }
        public String operation(){return switch(scope){case PERSONAL->OWN;case STORE->STORE;case COMPANY->ALL;case RANKING_STORE->RANK;};}
        String canonical(){return month+":"+scope.name()+":"+operation();}
    }
    /** 当前门店真实成员；业务身份缺失不补造、不把展示名作为身份键。 */
    public record Member(long userId,Long brokerId,String displayName) implements Serializable {
        public Member {
            AuthzContract.require(userId>0&&(brokerId==null||brokerId>0)&&displayName!=null&&!displayName.isBlank()
                    &&displayName.codePointCount(0,displayName.length())<=64);
        }
        String canonical(){return userId+":"+(brokerId==null?"-":brokerId)+":"
                +Base64.getUrlEncoder().withoutPadding().encodeToString(displayName.getBytes(StandardCharsets.UTF_8));}
        @Override public String toString(){return "SalesReportMember[受限]";}
    }
    public SalesReportScopeReceipt {
        AuthzContract.require(target!=null&&actor>0&&company>0&&permissionRevision>0&&credentialEpoch>=0&&members!=null);
        boolean personal=target.scope()==Scope.PERSONAL,companyWide=target.scope()==Scope.COMPANY,ranking=target.scope()==Scope.RANKING_STORE;
        AuthzContract.require(personal?broker!=null&&broker>0:broker==null);
        AuthzContract.require(companyWide?(storeOrg==null&&storeBusiness==null)
                :(storeOrg!=null&&storeOrg>0&&storeBusiness!=null&&storeBusiness>0));
        AuthzContract.require(ranking||members.isEmpty());
        members=List.copyOf(members);
        long prior=0;var brokers=new HashSet<Long>();
        for(var m:members){
            AuthzContract.require(m.userId()>prior&&(m.brokerId()==null||brokers.add(m.brokerId())));
            prior=m.userId();
        }
        AuthzContract.hash(requestHash);AuthzContract.hash(proofHash);
        AuthzContract.signature(AuthzContract.ALGORITHM,keyId,signature);
        AuthzContract.period(issuedAtEpochSecond,expiresAtEpochSecond,MAX_SECONDS);
    }
    public static String callerHash(Target target,AuthzResponse authorization,RequestBinding original){
        return hash(DOMAIN+"\n"+AuthzCanonicalHash.signedResponseHash(authorization)+"\n"
                +AuthzCanonicalHash.requestBindingHash(original)+"\n"+target.canonical());
    }
    /** Listing 只校验已签精确范围；实际调源必须另现验 Platform 专用 caller-proof。 */
    public void verifyScope(Target expected,Map<String,PublicKey> keys,Instant now){
        var key=keys.get(keyId);
        check(signature!=null&&key!=null&&target.equals(expected)&&ServiceIdentityCrypto.verify(DOMAIN,AuthzContract.ALGORITHM,
                payload(),ServiceIdentityCrypto.decodeSignature(signature),key));
        if(now.getEpochSecond()<issuedAtEpochSecond||now.getEpochSecond()>=expiresAtEpochSecond)throw new AuthzException(AuthzErrorCode.EXPIRED);
    }
    public String digest(){
        check(signature!=null);
        return AuthzCanonicalHash.bodyHash((Base64.getUrlEncoder().withoutPadding().encodeToString(payload())+"\n"+signature)
                .getBytes(StandardCharsets.US_ASCII));
    }
    public static SalesReportScopeReceipt issue(Target target,AuthzResponse authorization,RequestBinding original,CallerProof proof,
            long actor,long company,Long broker,Long storeOrg,Long storeBusiness,List<Member> members,long permissionRevision,long credentialEpoch,
            Instant now,long authorityDeadline,String keyId,PrivateKey key){
        long second=now.getEpochSecond(),until=Math.min(authorityDeadline,Math.min(second+MAX_SECONDS,deadline(authorization,original,proof)));
        if(until<=second)throw new AuthzException(AuthzErrorCode.EXPIRED);
        var unsigned=new SalesReportScopeReceipt(target,actor,company,broker,storeOrg,storeBusiness,members,permissionRevision,credentialEpoch,
                callerHash(target,authorization,original),hash(proof.signature()),keyId,second,until,null);
        unsigned.requireBound(authorization,original,proof);
        return new SalesReportScopeReceipt(target,actor,company,broker,storeOrg,storeBusiness,members,permissionRevision,credentialEpoch,
                unsigned.requestHash,unsigned.proofHash,keyId,second,until,ServiceIdentityCrypto.encodeSignature(
                ServiceIdentityCrypto.sign(DOMAIN,AuthzContract.ALGORITHM,unsigned.payload(),key)));
    }
    public void verify(Target expected,AuthzResponse authorization,RequestBinding original,String credentialDigest,CallerProof proof,
            Map<String,PublicKey> keys,Instant now){
        verifyScope(expected,keys,now);
        requireOriginal(expected,authorization,original,credentialDigest,now);
        requireBound(authorization,original,proof);
    }
    private void requireBound(AuthzResponse authorization,RequestBinding original,CallerProof proof) {
        var c=authorization.context();var ids=c.businessIdentities();
        check(CALLER.equals(c.audience())&&CALLER.equals(proof.callerService())&&"auth-service".equals(proof.audience())
                &&RPC==proof.operation()&&requestHash.equals(callerHash(target,authorization,original))&&requestHash.equals(proof.requestHash())
                &&proofHash.equals(hash(proof.signature()))&&issuedAtEpochSecond>=proof.issuedAtEpochSecond()
                &&expiresAtEpochSecond<=deadline(authorization,original,proof)&&Long.toString(actor).equals(c.actorId())
                &&permissionRevision==c.permissionRevision()&&credentialEpoch==c.credentialEpoch()
                &&Long.valueOf(company).equals(ids.get(AuthzContract.COMPANY_IDENTITY))
                &&(broker==null||broker.equals(ids.get("BROKER")))
                &&(storeOrg==null||storeOrg.equals(ids.get(AuthzContract.ORG_STORE_IDENTITY)))
                &&(storeBusiness==null||storeBusiness.equals(ids.get("STORE")))
                &&AuthzOperationPolicy.allows(target.operation(),c.allowedOperations(),authorization.snapshot().permissions()));
    }
    private static long deadline(AuthzResponse auth,RequestBinding original,CallerProof proof){
        return Math.min(original.expiresAtEpochSecond(),Math.min(proof.expiresAtEpochSecond(),AuthzDeadlines.effectiveDeadline(auth.context(),auth.snapshot(),auth.freshness())));
    }
    private byte[] payload(){
        var fields=new ArrayList<String>(List.of(keyId,requestHash,proofHash,Long.toString(issuedAtEpochSecond),Long.toString(expiresAtEpochSecond),
                target.canonical(),Long.toString(actor),Long.toString(company),nullable(broker),nullable(storeOrg),nullable(storeBusiness),
                Long.toString(permissionRevision),Long.toString(credentialEpoch),Integer.toString(members.size())));
        members.forEach(m->fields.add(m.canonical()));
        return String.join("\n",fields).getBytes(StandardCharsets.US_ASCII);
    }
    private static String nullable(Long value){return value==null?"-":value.toString();}
    private static String hash(String s){return AuthzCanonicalHash.bodyHash(s.getBytes(StandardCharsets.US_ASCII));}
    private static void check(boolean ok){AuthzContract.check(ok,AuthzErrorCode.PERMISSION_DENIED);}
    @Override public String toString(){return "SalesReportScopeReceipt[受限]";}

    public static void requireOriginal(Target target,AuthzResponse authorization,RequestBinding original,String credentialDigest,Instant now){
        check(target!=null&&authorization!=null&&original!=null&&credentialDigest!=null&&now!=null);
        var context=authorization.context();
        String base="/platform-operations/analytics/sales-reports/v1",monthPath=base+"/months/"+target.month(),path=original.targetPath();
        var query=new HashMap<String,String>();
        for(var pair:original.query())check(query.putIfAbsent(pair.name(),pair.value())==null);
        boolean get="GET".equals(original.method()),post="POST".equals(original.method());
        boolean route;
        if(target.scope()==Scope.RANKING_STORE){
            route=get&&(base+"/rankings").equals(path)&&target.month().equals(query.get("month"))
                    &&Set.of("month","metric","before","limit").containsAll(query.keySet())
                    &&(!query.containsKey("metric")||Set.of("CONFIRMED_COMMISSION","COMPLETED_COUNT","SIGNED_AMOUNT","SIGNED_COUNT").contains(query.get("metric")));
        }else{
            route=target.scope().name().equals(query.get("scope"))
                    &&((get&&monthPath.equals(path)&&query.size()==1)
                        ||(post&&(monthPath+"/refresh").equals(path)&&query.size()==1)
                        ||(get&&(monthPath+"/versions").equals(path)&&Set.of("scope","before","limit").containsAll(query.keySet()))
                        ||(get&&positiveVersionPath(monthPath+"/versions/",path)&&query.size()==1));
        }
        // 原始端点仅限定可核实的报告或排行，所有路径/查询及请求体摘要均签入；不接受外部人员/门店参数。
        check(route&&"gateway".equals(original.callerService())&&CALLER.equals(original.audience())&&CALLER.equals(context.audience())
                &&path.equals(original.originalPath())&&(!get||AuthzCanonicalHash.bodyHash(new byte[0]).equals(original.bodyHash()))
                &&original.runId()==null&&original.sessionId()==null&&context.runId()==null&&context.sessionId()==null
                &&original.requestId().equals(context.requestId())&&original.nonce().equals(context.nonce())
                &&original.policyDigest().equals(context.policyDigest())
                &&context.requestHash().equals(AuthzCanonicalHash.resolveRequestHashFromDigest(credentialDigest,original))
                &&now.getEpochSecond()<original.expiresAtEpochSecond()
                &&AuthzOperationPolicy.allows(target.operation(),context.allowedOperations(),authorization.snapshot().permissions()));
    }
    private static boolean positiveVersionPath(String prefix,String path){
        if(!path.startsWith(prefix))return false;
        String suffix=path.substring(prefix.length());
        if(!suffix.matches("[1-9][0-9]{0,18}"))return false;
        try{return Long.parseLong(suffix)>0;}catch(NumberFormatException invalid){return false;}
    }
}
