package com.bkanent.common.authz;

import com.bkanent.common.security.ServiceIdentityCrypto;
import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/** 四类已确认的 V3 业务命令：闭集、单用途、单目标、单原工作执行，不授予通用代理权限。 */
public final class StudioScopedAction {
    public static final String AGENT="agent-service";
    public static final AuthzRpcOperation BIND_RPC=AuthzRpcOperation.BIND_STUDIO_SCOPED_ACTION;
    public static final AuthzRpcOperation ADMIT_RPC=AuthzRpcOperation.ADMIT_STUDIO_SCOPED_APPROVAL;
    public static final AuthzRpcOperation RESUME_RPC=AuthzRpcOperation.BIND_STUDIO_SCOPED_APPROVED_ACTION;
    private static final String DOMAIN="bkanent:auth:studio-scoped-action:v1";
    private StudioScopedAction(){}
    public enum Action {
        VIEWING_FORMAL_BOOK("listing-master-service",true,true,"customer.viewing.appointment.source.own","listing.viewing.appointment.write.own"),
        VIEWING_TEMPORARY_BOOK("listing-master-service",true,false,"customer.temporary-buyer.appointment.source.own","listing.viewing.appointment.write.own"),
        SIGNING_PRECHECK("listing-master-service",true,false,"customer.signing.identity.own","listing.signing.precheck.own"),
        SIGNING_DRAFT("listing-master-service",true,true,"customer.signing.identity.own","listing.signing.precheck.own","listing.signing.write.own"),
        MARKETING_INDEPENDENT_TEXT_SUBMIT("marketing-content-service",false,false,"marketing.draft.write.own"),
        MARKETING_DEPARTMENT_APPLICATION("marketing-content-service",false,false,"marketing.campaign.publish"),
        SELLER_INTERVIEW_ELIGIBILITY("interview-service",true,false,"customer.read","interview.initiate","listing.transfer.evidence.write.own"),
        SELLER_INTERVIEW_START("interview-service",true,false,"customer.read","interview.initiate","listing.transfer.evidence.write.own");
        private final String provider;private final boolean broker,day;private final List<String> permissions;
        Action(String provider,boolean broker,boolean day,String...permissions){this.provider=provider;this.broker=broker;this.day=day;this.permissions=List.of(permissions).stream().sorted().toList();}
        public String provider(){return provider;}
        public List<String> permissions(){return permissions;}
        public boolean requiresBroker(){return broker;}
        public boolean requiresDayStore(){return day;}
    }
    public record Command(String requestId,String workId,String runId,String sessionId,Action action,String targetId,long version,String payloadHash,String authHash) implements Serializable {
        public Command{require(id(requestId)&&id(workId)&&id(runId)&&id(sessionId)&&action!=null&&id(targetId)&&version>=0&&hex(payloadHash)&&hex(authHash));}
        public String intentHash(){return hash(DOMAIN,"intent",requestId,workId,runId,sessionId,action.name(),action.provider(),targetId,Long.toString(version),payloadHash);}
        public String digest(){return hash(DOMAIN,"command",requestId,workId,runId,sessionId,action.name(),action.provider(),targetId,Long.toString(version),payloadHash,authHash);}
        @Override public String toString(){return "StudioScopedCommand[受限]";}
    }
    /** 原图明确安全门冻结的单一批次。不是一个新增业务审批。 */
    public record ApprovalAnchor(String approvalId,String subjectHash,long subjectVersion) implements Serializable{
        public ApprovalAnchor{require(id(approvalId)&&hex(subjectHash)&&subjectVersion>=0);}
        public String digest(){return hash(DOMAIN,"approval",approvalId,subjectHash,Long.toString(subjectVersion));}
    }
    /** 仅实际原批准回调已重验固定批次才产生；须与独立原受理账和当前父绑定一致。 */
    public record ApprovalResume(ApprovalAnchor original,String decisionHash,String approvalExecutionHash) implements Serializable{
        public ApprovalResume{require(original!=null&&hex(decisionHash)&&hex(approvalExecutionHash));}
        public String digest(){return hash(DOMAIN,"approval-resume",original.digest(),decisionHash,approvalExecutionHash);}
    }
    public static String approvalBindingHash(Command c,Delegation parent,ExecutionBinding child,RequestBinding request,String credentialDigest,ApprovalAnchor admitted,ApprovalResume resume){
        require((admitted==null)!=(resume==null));
        return hash(DOMAIN,"approval-bind",bindingHash(c,parent,child,request,credentialDigest),admitted==null?"-":admitted.digest(),resume==null?"-":resume.digest());
    }
    public record DayStore(String day,ListingRegistrationDayStoreReceipt.Store attributed,ListingRegistrationDayStoreReceipt.Store current) implements Serializable{
        public DayStore{require(day!=null&&day.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")&&attributed!=null&&current!=null);}
        String canonical(){return hash(day,store(attributed),store(current));}
        private static String store(ListingRegistrationDayStoreReceipt.Store s){return s.membership()+":"+s.organization()+":"+s.business()+":"+s.mappingVersion();}
    }
    public record IssuerProof(long issued,long expires,String keyId,String signature,DayStore dayStore,String ingressBodyHash) implements Serializable{
        public IssuerProof{require(issued>0&&expires>issued&&expires-issued<=AuthzDeadlines.REQUEST_SECONDS&&id(keyId)&&hex(ingressBodyHash));ServiceIdentityCrypto.decodeSignature(signature);}
        @Override public String toString(){return "StudioScopedIssuerProof[受限]";}
    }
    public record Grant(AuthzResponse bound,IssuerProof issuerProof) implements Serializable{public Grant{require(bound!=null&&issuerProof!=null);}}
    public record Delegation(AuthzResponse ingress,ExecutionBinding execution,AuthzResponse bound,IssuerProof issuerProof) implements Serializable{
        public Delegation(AuthzResponse ingress,ExecutionBinding execution,AuthzResponse bound){this(ingress,execution,bound,null);}
        public Delegation{require(ingress!=null&&execution!=null&&bound!=null);}
        public long deadline(){return Math.min(issuerProof==null?Long.MAX_VALUE:issuerProof.expires(),Math.min(execution.expiresAtEpochSecond(),
                Math.min(AuthzDeadlines.effectiveDeadline(ingress.context(),ingress.snapshot(),ingress.freshness()),AuthzDeadlines.effectiveDeadline(bound.context(),bound.snapshot(),bound.freshness()))));}
        public void verify(Command c,Map<String,PublicKey> keys,Instant now){
            AuthzSignature.verifyExecutionBindingResponse(ingress,execution,bound,keys,now);var ctx=bound.context();
            check(c!=null&&issuerProof!=null&&AGENT.equals(execution.callerService())&&c.runId().equals(execution.runId())&&c.sessionId().equals(execution.sessionId())
                &&c.digest().equals(execution.executionHash())&&c.authHash().equals(AuthzCanonicalHash.signedResponseHash(ingress))&&c.action().permissions().equals(execution.operations())
                &&ctx.companyId()!=null&&ctx.companyId()>0);
            if(c.action().requiresBroker())check(ctx.orgStoreId()!=null&&ctx.orgStoreId()>0&&ctx.businessIdentities().getOrDefault("BROKER",0L)>0);
            if(now.getEpochSecond()<issuerProof.issued()||now.getEpochSecond()>=deadline())throw new AuthzException(AuthzErrorCode.EXPIRED);
            var key=keys.get(issuerProof.keyId());check(key!=null&&issuerProof.keyId().equals(ctx.keyId())&&issuerProof.issued()>=ctx.issuedAtEpochSecond()&&c.action().requiresDayStore()==(issuerProof.dayStore()!=null));
            if(issuerProof.dayStore()!=null){var ds=issuerProof.dayStore();
                check(ds.day().equals(ListingRegistrationDayStoreReceipt.businessDate(now).toString())&&Long.valueOf(ds.current().organization()).equals(ctx.orgStoreId())&&Long.valueOf(ds.current().business()).equals(ctx.businessIdentities().get("STORE")));}
            check(ServiceIdentityCrypto.verify(DOMAIN,AuthzContract.ALGORITHM,bytes(c,ingress,execution,bound,issuerProof.issued(),issuerProof.expires(),issuerProof.keyId(),issuerProof.dayStore(),issuerProof.ingressBodyHash()),ServiceIdentityCrypto.decodeSignature(issuerProof.signature()),key));
        }
        @Override public String toString(){return "StudioScopedDelegation[受限]";}
    }
    public static String bindingHash(Command c,Delegation parent,ExecutionBinding child,RequestBinding original,String credentialDigest){
        require(c!=null&&parent!=null&&parent.issuerProof()==null&&child!=null&&original!=null&&hex(credentialDigest));
        return hash(DOMAIN,"bind",c.digest(),AuthzCanonicalHash.signedResponseHash(parent.ingress()),AuthzCanonicalHash.executionBindingRequestHash(parent.ingress(),parent.execution()),
            AuthzCanonicalHash.signedResponseHash(parent.bound()),AuthzCanonicalHash.executionBindingRequestHash(parent.ingress(),child),AuthzCanonicalHash.resolveRequestHashFromDigest(credentialDigest,original));
    }
    public static Grant issue(Command c,AuthzResponse original,ExecutionBinding child,AuthzResponse bound,Instant now,long deadline,String keyId,PrivateKey key,DayStore dayStore,String ingressBodyHash){
        long at=now.getEpochSecond(),until=Math.min(deadline,new Delegation(original,child,bound).deadline());
        require(until>at&&c.digest().equals(child.executionHash())&&c.action().requiresDayStore()==(dayStore!=null));
        byte[] signed=ServiceIdentityCrypto.sign(DOMAIN,AuthzContract.ALGORITHM,bytes(c,original,child,bound,at,until,keyId,dayStore,ingressBodyHash),key);
        return new Grant(bound,new IssuerProof(at,until,keyId,ServiceIdentityCrypto.encodeSignature(signed),dayStore,ingressBodyHash));
    }
    private static byte[] bytes(Command c,AuthzResponse ingress,ExecutionBinding child,AuthzResponse bound,long at,long until,String keyId,DayStore ds,String body){
        return hash(DOMAIN,"issued",c.digest(),AuthzCanonicalHash.signedResponseHash(ingress),AuthzCanonicalHash.executionBindingRequestHash(ingress,child),AuthzCanonicalHash.signedResponseHash(bound),
            Long.toString(at),Long.toString(until),keyId,ds==null?"-":ds.canonical(),body).getBytes(StandardCharsets.US_ASCII);
    }
    public static String hash(String...parts){var b=new StringBuilder();for(String part:parts)b.append(part.length()).append(':').append(part);return AuthzCanonicalHash.bodyHash(b.toString().getBytes(StandardCharsets.UTF_8));}
    private static boolean id(String s){return s!=null&&s.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}");}
    private static boolean hex(String s){return s!=null&&s.matches("[0-9a-f]{64}");}
    private static void require(boolean valid){if(!valid)throw new IllegalArgumentException("受限业务命令无效");}
    private static void check(boolean valid){if(!valid)throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
}
