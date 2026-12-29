package com.bkanent.common.authz;
import com.bkanent.common.security.ServiceIdentityCrypto;
import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.*;

/** 仅真人明确复盘两动作；不借用原 Gateway 复盘HTTP短票，也不转交用户令牌。 */
public final class ReviewScopedDelegation {
    public static final String AGENT="agent-service",TARGET="platform-operations-service",AUTH="auth-service";
    public static final String WRITE=ReviewAssigneeScopeReceipt.WRITE,CONFIRM=ReviewAssigneeScopeReceipt.CONFIRM;
    public static final String REPORT=SalesReportScopeReceipt.STORE,WORK_READ="agent.workflow.read",REVIEW_READ="business.review.read.store";
    public static final AuthzRpcOperation RPC=AuthzRpcOperation.CHECK_SCOPED_REVIEW_DELEGATION;
    public static final int MAX_BODY=32*1024,MAX_RECEIPT_SECONDS=5;
    private static final String DOMAIN="bkanent:auth:review-scoped-delegation:v1";
    private static final String UUID_PATTERN="[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}";
    private static final SecureRandom RANDOM=new SecureRandom();
    private ReviewScopedDelegation(){}
    public record Intent(String operation,String actor,long company,long storeOrg,long storeBusiness,
            String workId,String runId,String sessionId,String reviewId,String requestId,String bodyHash) implements Serializable {
        public Intent {
            AuthzContract.require(ReviewAssigneeScopeReceipt.validOperation(operation)&&company>0&&storeOrg>0&&storeBusiness>0);
            AuthzContract.actor(actor);
            AuthzContract.require(workId!=null&&workId.matches(UUID_PATTERN)&&reviewId!=null&&reviewId.matches(UUID_PATTERN)
                    &&requestId!=null&&requestId.matches("[A-Za-z0-9._:-]{1,128}"));
            AuthzContract.text(runId,128);AuthzContract.text(sessionId,128);AuthzContract.hash(bodyHash);
        }
        public String path(){return "/agent/studio/v1/works/"+workId+"/review-plans/"+reviewId+(WRITE.equals(operation)?"/prepare":"/confirm");}
        // 同人同Work同原请求固定域号；不随版本、重试、正文改动而改变，域原回执仍可检查冲突。
        public String domainRequestId(){return UUID.nameUUIDFromBytes(String.join("\n",DOMAIN,actor,workId,reviewId,operation,requestId)
                .getBytes(StandardCharsets.UTF_8)).toString();}

        public String executionHash(){return hash(DOMAIN+"\n"+TARGET+"\n"+String.join("\n",operation,actor,Long.toString(company),
                Long.toString(storeOrg),Long.toString(storeBusiness),workId,runId,sessionId,reviewId,requestId,bodyHash));}
        public void requireBody(byte[] bytes){
            AuthzContract.check(bytes!=null&&bytes.length>0&&bytes.length<=MAX_BODY&&bodyHash.equals(AuthzCanonicalHash.bodyHash(bytes)),AuthzErrorCode.CONTEXT_CONFLICT);
        }
        @Override public String toString(){return "ScopedReviewIntent[受限]";}
    }
    /** 已认证原请求和Auth独立签发的单操作执行绑定；只携带原凭据不可逆摘要。 */
    public record Admission(Intent intent,RequestBinding original,String credentialDigest,AuthzResponse ingress,
                            ExecutionBinding execution,AuthzResponse bound,CallerProof agentProof) implements Serializable {
        public Admission {
            AuthzContract.require(intent!=null&&original!=null&&ingress!=null&&execution!=null&&bound!=null&&agentProof!=null&&agentProof.signature()!=null);
            AuthzContract.hash(credentialDigest);
        }
        public String agentHash(){return requestDigest(intent,original,ingress,execution,bound);}
        public String platformHash(){return hash(DOMAIN+"\n"+agentHash()+"\n"+hash(agentProof.signature()));}
        public void verify(Map<String,PublicKey> authority,Map<String,PublicKey> agentKeys,Instant now){
            AuthzSignature.verifyExecutionBindingResponse(ingress,execution,bound,authority,now);
            var parent=ingress.context();var current=bound.context();String op=intent.operation();
            denied("gateway".equals(original.callerService())&&AGENT.equals(original.audience())
                    &&AGENT.equals(parent.audience())&&"POST".equals(original.method())&&original.query().isEmpty()
                    &&intent.path().equals(original.targetPath())&&intent.path().equals(original.originalPath())
                    &&original.runId()==null&&original.sessionId()==null&&parent.runId()==null&&parent.sessionId()==null
                    &&original.requestId().equals(parent.requestId())&&original.nonce().equals(parent.nonce())
                    &&original.policyDigest().equals(parent.policyDigest())&&intent.bodyHash().equals(original.bodyHash())
                    &&parent.requestHash().equals(AuthzCanonicalHash.resolveRequestHashFromDigest(credentialDigest,original))
                    &&now.getEpochSecond()<original.expiresAtEpochSecond()
                    &&intent.actor().equals(parent.actorId())&&intent.actor().equals(current.actorId())
                    &&intent.runId().equals(current.runId())&&intent.sessionId().equals(current.sessionId())
                    &&AGENT.equals(execution.callerService())&&intent.executionHash().equals(execution.executionHash())
                    &&List.of(op).equals(execution.operations())&&List.of(op).equals(current.allowedOperations())
                    &&current.permissionRevision()==parent.permissionRevision()&&current.credentialEpoch()==parent.credentialEpoch()
                    &&Long.valueOf(intent.company()).equals(current.businessIdentities().get(AuthzContract.COMPANY_IDENTITY))
                    &&Long.valueOf(intent.storeOrg()).equals(current.businessIdentities().get(AuthzContract.ORG_STORE_IDENTITY))
                    &&Long.valueOf(intent.storeBusiness()).equals(current.businessIdentities().get("STORE")));
            // 现行报表及本人读取是独立既有前置权限，不扩大本次委托操作。
            for(String code:requiredPermissions(op))denied(AuthzOperationPolicy.allows(code,parent.allowedOperations(),ingress.snapshot().permissions())
                    &&bound.snapshot().permissions().contains(code));
            AuthzSignature.verifyCallerProof(agentProof,AGENT,TARGET,RPC,agentProof.requestId(),agentHash(),agentProof.nonce(),
                    Set.of(RPC),agentKeys,now);
            denied(!agentProof.nonce().equals(original.nonce())&&!agentProof.nonce().equals(execution.nonce())
                    &&agentProof.issuedAtEpochSecond()>=current.issuedAtEpochSecond()&&agentProof.expiresAtEpochSecond()<=deadline());
        }
        public long deadline(){return Math.min(original.expiresAtEpochSecond(),Math.min(execution.expiresAtEpochSecond(),
                Math.min(AuthzDeadlines.effectiveDeadline(ingress.context(),ingress.snapshot(),ingress.freshness()),
                        AuthzDeadlines.effectiveDeadline(bound.context(),bound.snapshot(),bound.freshness()))));}
        @Override public String toString(){return "ScopedReviewAdmission[受限]";}
    }
    public static List<String> requiredPermissions(String operation){
        AuthzContract.require(ReviewAssigneeScopeReceipt.validOperation(operation));
        return List.of(operation,REPORT,WORK_READ,REVIEW_READ);
    }
    public static String requestDigest(Intent intent,RequestBinding original,AuthzResponse ingress,ExecutionBinding execution,AuthzResponse bound){
        return hash(DOMAIN+"\n"+intent.executionHash()+"\n"+AuthzCanonicalHash.requestBindingHash(original)+"\n"
                +AuthzCanonicalHash.signedResponseHash(ingress)+"\n"+AuthzCanonicalHash.executionBindingRequestHash(ingress,execution)
                +"\n"+AuthzCanonicalHash.signedResponseHash(bound));
    }
    public static CallerProof sign(String caller,String audience,String requestHash,long deadline,String keyId,PrivateKey key,Instant now){
        byte[] bytes=new byte[32];RANDOM.nextBytes(bytes);long at=now.getEpochSecond(),end=Math.min(at+AuthzDeadlines.REQUEST_SECONDS,deadline);
        if(end<=at)throw new AuthzException(AuthzErrorCode.EXPIRED);
        return AuthzSignature.sign(new CallerProof(caller,audience,RPC,UUID.randomUUID().toString(),requestHash,
                Base64.getUrlEncoder().withoutPadding().encodeToString(bytes),at,end,AuthzContract.ALGORITHM,keyId,null),key);
    }
    /** Auth真实当前角色、唯一主店及准确命令的负责人短票，不可用于其它入口。 */
    public record ScopeReceipt(String operation,String requestHash,String proofHash,long actor,long company,long storeOrg,long storeBusiness,
            List<ReviewAssigneeScopeReceipt.Member> members,long permissionRevision,long credentialEpoch,
            String keyId,long issuedAtEpochSecond,long expiresAtEpochSecond,String signature) implements Serializable {
        public ScopeReceipt {
            AuthzContract.require(ReviewAssigneeScopeReceipt.validOperation(operation)&&actor>0&&company>0&&storeOrg>0&&storeBusiness>0
                    &&permissionRevision>0&&credentialEpoch>=0&&members!=null);
            members=List.copyOf(members);long last=0;
            for(var member:members){AuthzContract.require(member.actorId()>last);last=member.actorId();}
            AuthzContract.hash(requestHash);AuthzContract.hash(proofHash);
            AuthzContract.signature(AuthzContract.ALGORITHM,keyId,signature);
            AuthzContract.period(issuedAtEpochSecond,expiresAtEpochSecond,MAX_RECEIPT_SECONDS);
        }
        public static ScopeReceipt issue(Admission admission,CallerProof platform,List<ReviewAssigneeScopeReceipt.Member> members,
                                     long deadline,String keyId,PrivateKey key,Instant now){
            var intent=admission.intent();var context=admission.bound().context();long at=now.getEpochSecond();
            long until=Math.min(deadline,Math.min(at+MAX_RECEIPT_SECONDS,Math.min(admission.deadline(),
                    Math.min(platform.expiresAtEpochSecond(),admission.agentProof().expiresAtEpochSecond()))));
            if(until<=at)throw new AuthzException(AuthzErrorCode.EXPIRED);
            var unsigned=new ScopeReceipt(intent.operation(),admission.platformHash(),hash(platform.signature()),Long.parseLong(intent.actor()),
                    intent.company(),intent.storeOrg(),intent.storeBusiness(),members,context.permissionRevision(),context.credentialEpoch(),
                    keyId,at,until,null);
            unsigned.requireBound(admission,platform);
            return new ScopeReceipt(unsigned.operation,unsigned.requestHash,unsigned.proofHash,unsigned.actor,unsigned.company,unsigned.storeOrg,
                    unsigned.storeBusiness,unsigned.members,unsigned.permissionRevision,unsigned.credentialEpoch,keyId,at,until,
                    ServiceIdentityCrypto.encodeSignature(ServiceIdentityCrypto.sign(DOMAIN,AuthzContract.ALGORITHM,unsigned.payload(),key)));
        }
        public void verify(Admission admission,CallerProof platform,Map<String,PublicKey> authority,Instant now){
            PublicKey key=authority.get(keyId);
            denied(key!=null&&signature!=null&&ServiceIdentityCrypto.verify(DOMAIN,AuthzContract.ALGORITHM,payload(),
                    ServiceIdentityCrypto.decodeSignature(signature),key));
            requireLive(now);requireBound(admission,platform);
        }
        public void requireLive(Instant now){if(now.getEpochSecond()<issuedAtEpochSecond||now.getEpochSecond()>=expiresAtEpochSecond)
            throw new AuthzException(AuthzErrorCode.EXPIRED);}
        private void requireBound(Admission admission,CallerProof platform){
            var intent=admission.intent();var context=admission.bound().context();
            denied(TARGET.equals(platform.callerService())&&AUTH.equals(platform.audience())&&RPC==platform.operation()
                    &&operation.equals(intent.operation())&&requestHash.equals(admission.platformHash())&&requestHash.equals(platform.requestHash())
                    &&proofHash.equals(hash(platform.signature()))&&actor==Long.parseLong(intent.actor())&&company==intent.company()
                    &&storeOrg==intent.storeOrg()&&storeBusiness==intent.storeBusiness()&&permissionRevision==context.permissionRevision()
                    &&credentialEpoch==context.credentialEpoch()&&issuedAtEpochSecond>=platform.issuedAtEpochSecond()
                    &&expiresAtEpochSecond<=Math.min(admission.deadline(),Math.min(platform.expiresAtEpochSecond(),admission.agentProof().expiresAtEpochSecond())));
        }
        private byte[] payload(){
            var lines=new ArrayList<String>(List.of(keyId,requestHash,proofHash,Long.toString(issuedAtEpochSecond),Long.toString(expiresAtEpochSecond),
                    operation,Long.toString(actor),Long.toString(company),Long.toString(storeOrg),Long.toString(storeBusiness),
                    Long.toString(permissionRevision),Long.toString(credentialEpoch),Integer.toString(members.size())));
            members.forEach(m->lines.add(m.canonical()));return String.join("\n",lines).getBytes(StandardCharsets.US_ASCII);
        }
        @Override public String toString(){return "ScopedReviewReceipt[受限]";}
    }
    private static String hash(String value){return AuthzCanonicalHash.bodyHash(value.getBytes(StandardCharsets.UTF_8));}
    private static void denied(boolean good){AuthzContract.check(good,AuthzErrorCode.PERMISSION_DENIED);}
}
