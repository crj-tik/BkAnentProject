package com.bkanent.common.authz;

import com.bkanent.common.security.ServiceIdentityCrypto;
import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.time.Instant;
import java.util.*;

/** 精确复盘登记请求的负责人名单短票；不含客户、交易、其他部门或用户通用授权。 */
public record ReviewAssigneeScopeReceipt(String operation,long actor,long company,long storeOrg,long storeBusiness,
        List<Member> members,long permissionRevision,long credentialEpoch,String requestHash,String proofHash,
        String keyId,long issuedAtEpochSecond,long expiresAtEpochSecond,String signature) implements Serializable {
    public static final String CALLER="platform-operations-service";
    public static final AuthzRpcOperation RPC=AuthzRpcOperation.CHECK_REVIEW_ASSIGNEE_SCOPE;
    public static final String WRITE="business.review.plan.write.store",CONFIRM="business.review.plan.confirm.store",
            ACTION_READ="business.review.action.read.own",ACTION_FEEDBACK="business.review.action.feedback.own";
    private static final String DOMAIN="bkanent:auth:review-assignee-scope:v1";
    private static final String BASE="/platform-operations/reviews";
    private static final String ID="[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}";
    public static final int MAX_SECONDS=5;

    public record Member(long actorId,String displayName) implements Serializable {
        public Member {
            AuthzContract.require(actorId>0&&displayName!=null&&!displayName.isBlank()
                    &&displayName.codePointCount(0,displayName.length())<=64);
        }
        String canonical(){return actorId+":"+Base64.getUrlEncoder().withoutPadding()
                .encodeToString(displayName.getBytes(StandardCharsets.UTF_8));}
        @Override public String toString(){return "ReviewAssigneeMember[受限]";}
    }

    public ReviewAssigneeScopeReceipt {
        AuthzContract.require(validOperation(operation)&&actor>0&&company>0&&storeOrg>0&&storeBusiness>0
                &&permissionRevision>0&&credentialEpoch>=0&&members!=null);
        members=List.copyOf(members);
        long previous=0;
        for(var member:members){AuthzContract.require(member.actorId()>previous);previous=member.actorId();}
        AuthzContract.hash(requestHash);AuthzContract.hash(proofHash);
        AuthzContract.signature(AuthzContract.ALGORITHM,keyId,signature);
        AuthzContract.period(issuedAtEpochSecond,expiresAtEpochSecond,MAX_SECONDS);
    }

    public static boolean validOperation(String operation){return WRITE.equals(operation)||CONFIRM.equals(operation);}

    public static String callerHash(String operation,AuthzResponse ingress,RequestBinding original){
        return hash(DOMAIN+"\n"+AuthzCanonicalHash.signedResponseHash(ingress)+"\n"
                +AuthzCanonicalHash.requestBindingHash(original)+"\n"+operation);
    }

    // 仅真实当前 HTTP 计划入口可签；对话代理不能借这个源生成或确认计划。
    public static void requireOriginal(String operation,AuthzResponse ingress,RequestBinding original,
            String credentialDigest,Instant now){
        check(validOperation(operation)&&ingress!=null&&original!=null&&credentialDigest!=null&&now!=null);
        var path=original.targetPath();var context=ingress.context();
        boolean get="GET".equals(original.method()),post="POST".equals(original.method());
        boolean route=WRITE.equals(operation)
                ? (get&&(BASE+"/assignees").equals(path))||(post&&path.matches(BASE+"/"+ID+"/plans"))
                : post&&path.matches(BASE+"/"+ID+"/plans/confirm");
        check(route&&original.query().isEmpty()&&"gateway".equals(original.callerService())
                &&CALLER.equals(original.audience())&&CALLER.equals(context.audience())
                &&path.equals(original.originalPath())&&(!get||AuthzCanonicalHash.bodyHash(new byte[0]).equals(original.bodyHash()))
                &&original.runId()==null&&original.sessionId()==null&&context.runId()==null&&context.sessionId()==null
                &&original.requestId().equals(context.requestId())&&original.nonce().equals(context.nonce())
                &&original.policyDigest().equals(context.policyDigest())
                &&context.requestHash().equals(AuthzCanonicalHash.resolveRequestHashFromDigest(credentialDigest,original))
                &&now.getEpochSecond()<original.expiresAtEpochSecond()
                &&AuthzOperationPolicy.allows(operation,context.allowedOperations(),ingress.snapshot().permissions()));
    }

    public static ReviewAssigneeScopeReceipt issue(String operation,AuthzResponse ingress,RequestBinding original,CallerProof proof,
            long actor,long company,long org,long store,List<Member> members,long revision,long epoch,Instant now,
            long authorityDeadline,String keyId,PrivateKey key) {
        long at=now.getEpochSecond(),until=Math.min(authorityDeadline,Math.min(at+MAX_SECONDS,deadline(ingress,original,proof)));
        if(until<=at)throw new AuthzException(AuthzErrorCode.EXPIRED);
        var unsigned=new ReviewAssigneeScopeReceipt(operation,actor,company,org,store,members,revision,epoch,
                callerHash(operation,ingress,original),hash(proof.signature()),keyId,at,until,null);
        unsigned.requireBound(ingress,original,proof);
        return new ReviewAssigneeScopeReceipt(operation,actor,company,org,store,members,revision,epoch,unsigned.requestHash,
                unsigned.proofHash,keyId,at,until,ServiceIdentityCrypto.encodeSignature(
                ServiceIdentityCrypto.sign(DOMAIN,AuthzContract.ALGORITHM,unsigned.payload(),key)));
    }

    public void verify(String expected,AuthzResponse ingress,RequestBinding original,String credentialDigest,CallerProof proof,
            Map<String,PublicKey> authorityKeys,Instant now){
        var key=authorityKeys.get(keyId);
        check(signature!=null&&key!=null&&operation.equals(expected)&&ServiceIdentityCrypto.verify(DOMAIN,
                AuthzContract.ALGORITHM,payload(),ServiceIdentityCrypto.decodeSignature(signature),key));
        if(now.getEpochSecond()<issuedAtEpochSecond||now.getEpochSecond()>=expiresAtEpochSecond)
            throw new AuthzException(AuthzErrorCode.EXPIRED);
        requireOriginal(expected,ingress,original,credentialDigest,now);
        requireBound(ingress,original,proof);
    }

    private void requireBound(AuthzResponse ingress,RequestBinding original,CallerProof proof){
        var context=ingress.context();var ids=context.businessIdentities();
        check(CALLER.equals(context.audience())&&CALLER.equals(proof.callerService())&&"auth-service".equals(proof.audience())
                &&RPC==proof.operation()&&requestHash.equals(callerHash(operation,ingress,original))&&requestHash.equals(proof.requestHash())
                &&proofHash.equals(hash(proof.signature()))&&issuedAtEpochSecond>=proof.issuedAtEpochSecond()
                &&expiresAtEpochSecond<=deadline(ingress,original,proof)&&Long.toString(actor).equals(context.actorId())
                &&permissionRevision==context.permissionRevision()&&credentialEpoch==context.credentialEpoch()
                &&Long.valueOf(company).equals(ids.get(AuthzContract.COMPANY_IDENTITY))
                &&Long.valueOf(storeOrg).equals(ids.get(AuthzContract.ORG_STORE_IDENTITY))
                &&Long.valueOf(storeBusiness).equals(ids.get("STORE"))
                &&AuthzOperationPolicy.allows(operation,context.allowedOperations(),ingress.snapshot().permissions()));
    }
    private static long deadline(AuthzResponse auth,RequestBinding original,CallerProof proof){
        return Math.min(original.expiresAtEpochSecond(),Math.min(proof.expiresAtEpochSecond(),
                AuthzDeadlines.effectiveDeadline(auth.context(),auth.snapshot(),auth.freshness())));
    }
    private byte[] payload(){
        var fields=new ArrayList<String>(List.of(keyId,requestHash,proofHash,Long.toString(issuedAtEpochSecond),
                Long.toString(expiresAtEpochSecond),operation,Long.toString(actor),Long.toString(company),Long.toString(storeOrg),
                Long.toString(storeBusiness),Long.toString(permissionRevision),Long.toString(credentialEpoch),Integer.toString(members.size())));
        members.forEach(m->fields.add(m.canonical()));
        return String.join("\n",fields).getBytes(StandardCharsets.US_ASCII);
    }
    private static String hash(String value){return AuthzCanonicalHash.bodyHash(value.getBytes(StandardCharsets.US_ASCII));}
    private static void check(boolean valid){AuthzContract.check(valid,AuthzErrorCode.PERMISSION_DENIED);}
    @Override public String toString(){return "ReviewAssigneeScopeReceipt[受限]";}
}
