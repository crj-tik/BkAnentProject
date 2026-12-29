package com.bkanent.common.authz;
import com.bkanent.common.security.ServiceIdentityCrypto;
import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.YearMonth;
import java.util.*;

/** 仅复盘已发布本店月报的两种读取形状（首次核验/精确版本复查），不是销售写或任意代理短票。 */
public final class ReviewListingSourceScope {
    private ReviewListingSourceScope(){}
    public static final String CALLER="platform-operations-service",LISTING="listing-master-service",AUTH="auth-service";
    public static final String PATH="/platform-operations/reviews/listing-source/v1";
    public static final String OP=SalesReportScopeReceipt.STORE,REVIEW_READ="business.review.read.store";
    public static final String PURPOSE="STORE_REVIEW_SALES_SOURCE_CHECK";
    public static final AuthzRpcOperation ADMIT=AuthzRpcOperation.CHECK_REVIEW_LISTING_SOURCE_SCOPE;
    public static final AuthzRpcOperation READ=AuthzRpcOperation.READ_REVIEW_LISTING_SOURCE;
    private static final String DOMAIN="bkanent:auth:review-listing-source:v1";
    public static final int MAX_SECONDS=5;
    private static final SecureRandom RANDOM=new SecureRandom();
    public record Target(String month,String reportId,long reportVersion,String reportDigest,
                         String sourceRef,String sourceVersion,String sourceDigest) implements Serializable {
        public Target {
            AuthzContract.require(month!=null&&month.matches("[1-9][0-9]{3}-(0[1-9]|1[0-2])")
                    &&reportId!=null&&reportId.matches("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}")&&reportVersion>0);
            YearMonth.parse(month);AuthzContract.hash(reportDigest);
            boolean first=sourceRef==null&&sourceVersion==null&&sourceDigest==null;
            if(!first){AuthzContract.hash(sourceRef);AuthzContract.hash(sourceVersion);AuthzContract.hash(sourceDigest);}
        }
        public boolean recheck(){return sourceRef!=null;}
        Map<String,String> query(){
            var m=new LinkedHashMap<String,String>();m.put("month",month);m.put("reportId",reportId);m.put("reportVersion",Long.toString(reportVersion));m.put("reportDigest",reportDigest);
            if(recheck()){m.put("sourceRef",sourceRef);m.put("sourceVersion",sourceVersion);m.put("sourceDigest",sourceDigest);}return m;
        }
        String canonical(){return String.join("\n",PURPOSE,OP,month,reportId,Long.toString(reportVersion),reportDigest,
                Objects.toString(sourceRef,"-"),Objects.toString(sourceVersion,"-"),Objects.toString(sourceDigest,"-"));}
    }
    public record Receipt(Target target,long actor,long company,long storeOrg,long storeBusiness,long permissionRevision,long credentialEpoch,
                          String requestHash,String proofHash,String keyId,long issuedAtEpochSecond,long expiresAtEpochSecond,String signature) implements Serializable {
        public Receipt{
            AuthzContract.require(target!=null&&actor>0&&company>0&&storeOrg>0&&storeBusiness>0&&permissionRevision>0&&credentialEpoch>=0);
            AuthzContract.hash(requestHash);AuthzContract.hash(proofHash);AuthzContract.signature(AuthzContract.ALGORITHM,keyId,signature);
            AuthzContract.period(issuedAtEpochSecond,expiresAtEpochSecond,MAX_SECONDS);
        }
        public static Receipt issue(Target target,AuthzResponse ingress,RequestBinding original,CallerProof proof,long actor,long company,
                long storeOrg,long storeBusiness,long revision,long epoch,long authorityDeadline,String keyId,PrivateKey key,Instant now){
            long second=now.getEpochSecond(),until=Math.min(authorityDeadline,Math.min(second+MAX_SECONDS,deadline(ingress,original,proof)));
            if(until<=second)throw new AuthzException(AuthzErrorCode.EXPIRED);
            var unsigned=new Receipt(target,actor,company,storeOrg,storeBusiness,revision,epoch,callerHash(target,ingress,original),
                    hash(proof.signature()),keyId,second,until,null);
            unsigned.requireBound(ingress,original,proof);
            return new Receipt(target,actor,company,storeOrg,storeBusiness,revision,epoch,unsigned.requestHash,unsigned.proofHash,keyId,second,until,
                    ServiceIdentityCrypto.encodeSignature(ServiceIdentityCrypto.sign(DOMAIN,AuthzContract.ALGORITHM,unsigned.payload(),key)));
        }
        public void verifyScope(Map<String,PublicKey> authority,Instant now){
            var key=authority.get(keyId);
            check(key!=null&&signature!=null&&ServiceIdentityCrypto.verify(DOMAIN,AuthzContract.ALGORITHM,payload(),
                    ServiceIdentityCrypto.decodeSignature(signature),key));
            if(now.getEpochSecond()<issuedAtEpochSecond||now.getEpochSecond()>=expiresAtEpochSecond)throw new AuthzException(AuthzErrorCode.EXPIRED);
        }
        public void verify(Target expected,AuthzResponse ingress,RequestBinding original,String credential,CallerProof proof,Map<String,PublicKey> authority,Instant now){
            verifyScope(authority,now);check(target.equals(expected));requireOriginal(expected,ingress,original,credential,now);requireBound(ingress,original,proof);
        }
        public String digest(){check(signature!=null);return hash(Base64.getUrlEncoder().withoutPadding().encodeToString(payload())+"\n"+signature);}
        private void requireBound(AuthzResponse ingress,RequestBinding original,CallerProof proof){
            var c=ingress.context();var ids=c.businessIdentities();
            check(CALLER.equals(proof.callerService())&&AUTH.equals(proof.audience())&&proof.operation()==ADMIT
                    &&requestHash.equals(callerHash(target,ingress,original))&&requestHash.equals(proof.requestHash())
                    &&proofHash.equals(hash(proof.signature()))&&issuedAtEpochSecond>=proof.issuedAtEpochSecond()&&expiresAtEpochSecond<=deadline(ingress,original,proof)
                    &&Long.toString(actor).equals(c.actorId())&&permissionRevision==c.permissionRevision()&&credentialEpoch==c.credentialEpoch()
                    &&Long.valueOf(company).equals(ids.get(AuthzContract.COMPANY_IDENTITY))&&Long.valueOf(storeOrg).equals(ids.get(AuthzContract.ORG_STORE_IDENTITY))
                    &&Long.valueOf(storeBusiness).equals(ids.get("STORE"))&&allowed(ingress));
        }
        private byte[] payload(){return String.join("\n",keyId,requestHash,proofHash,Long.toString(issuedAtEpochSecond),
                Long.toString(expiresAtEpochSecond),target.canonical(),Long.toString(actor),Long.toString(company),Long.toString(storeOrg),
                Long.toString(storeBusiness),Long.toString(permissionRevision),Long.toString(credentialEpoch)).getBytes(StandardCharsets.US_ASCII);}
        @Override public String toString(){return "ReviewListingSourceReceipt[受限]";}
    }
    public static void requireOriginal(Target target,AuthzResponse ingress,RequestBinding original,String credential,Instant now){
        check(target!=null&&ingress!=null&&original!=null&&credential!=null&&now!=null);
        var c=ingress.context();var query=new HashMap<String,String>();
        for(var pair:original.query())check(query.putIfAbsent(pair.name(),pair.value())==null);
        // 只读路径的全部查询和空原请求体已独立绑定；不接受报表旧路径或客户自报店。
        check("gateway".equals(original.callerService())&&CALLER.equals(original.audience())&&CALLER.equals(c.audience())
                &&"GET".equals(original.method())&&PATH.equals(original.targetPath())&&PATH.equals(original.originalPath())
                &&target.query().equals(query)&&original.bodyHash().equals(AuthzCanonicalHash.bodyHash(new byte[0]))
                &&original.runId()==null&&original.sessionId()==null&&c.runId()==null&&c.sessionId()==null
                &&original.requestId().equals(c.requestId())&&original.nonce().equals(c.nonce())&&original.policyDigest().equals(c.policyDigest())
                &&c.requestHash().equals(AuthzCanonicalHash.resolveRequestHashFromDigest(credential,original))
                &&now.getEpochSecond()<original.expiresAtEpochSecond()&&allowed(ingress));
    }
    private static boolean allowed(AuthzResponse a){return AuthzOperationPolicy.allows(OP,a.context().allowedOperations(),a.snapshot().permissions())
            &&AuthzOperationPolicy.allows(REVIEW_READ,a.context().allowedOperations(),a.snapshot().permissions());}
    public static String callerHash(Target target,AuthzResponse ingress,RequestBinding original){return hash(DOMAIN+"\n"+target.canonical()+"\n"
            +AuthzCanonicalHash.signedResponseHash(ingress)+"\n"+AuthzCanonicalHash.requestBindingHash(original));}
    public static String sourceIdentity(Receipt r){return hash(DOMAIN+"\n"+PURPOSE+"\n"+r.target().month()+"\n"
            +r.company()+"\n"+r.storeOrg()+"\n"+r.storeBusiness());}
    public static CallerProof sign(String audience,AuthzRpcOperation operation,String requestHash,long until,String keyId,PrivateKey key,Instant now){
        check((AUTH.equals(audience)&&ADMIT==operation)||(LISTING.equals(audience)&&READ==operation));
        long second=now.getEpochSecond(),end=Math.min(until,second+MAX_SECONDS);
        if(end<=second)throw new AuthzException(AuthzErrorCode.EXPIRED);
        byte[] bytes=new byte[32];RANDOM.nextBytes(bytes);
        return AuthzSignature.sign(new CallerProof(CALLER,audience,operation,UUID.randomUUID().toString(),requestHash,
                Base64.getUrlEncoder().withoutPadding().encodeToString(bytes),second,end,AuthzContract.ALGORITHM,keyId,null),key);
    }
    public static long deadline(AuthzResponse ingress,RequestBinding original,CallerProof proof){return Math.min(original.expiresAtEpochSecond(),
            Math.min(proof.expiresAtEpochSecond(),AuthzDeadlines.effectiveDeadline(ingress.context(),ingress.snapshot(),ingress.freshness())));}
    /** 独立签名根校验，避免配置误把本服务私钥当作Auth或对端的真实签名。 */
    public static void requireSeparateSigningKey(PrivateKey signing,Collection<PublicKey> otherKeys){
        byte[] challenge="review-listing-source-key-separation".getBytes(StandardCharsets.US_ASCII);
        var signature=ServiceIdentityCrypto.sign(DOMAIN+":key-check",AuthzContract.ALGORITHM,challenge,signing);
        if(otherKeys.stream().anyMatch(key->ServiceIdentityCrypto.verify(DOMAIN+":key-check",AuthzContract.ALGORITHM,challenge,signature,key)))
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
    }
    private static String hash(String s){return AuthzCanonicalHash.bodyHash(s.getBytes(StandardCharsets.US_ASCII));}
    private static void check(boolean ok){AuthzContract.check(ok,AuthzErrorCode.PERMISSION_DENIED);}
}
