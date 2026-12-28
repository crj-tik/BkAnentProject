package com.bkanent.common.authz;

import com.bkanent.common.security.ServiceIdentityCrypto;
import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.time.Instant;
import java.util.HashSet;
import java.util.Map;
import java.util.UUID;
import static com.bkanent.common.authz.ListingRegistrationDayStoreReceipt.Store;

/** 独立费率申请/审批只证明同一签约前来源、同一侧及实际当前店；不授签约或提报其他业务权限。 */
public record ListingCommissionRateStoreReceipt(Target target,long actor,long company,Store handlerStore,Store operatorStore,
        SupervisorBinding supervisor,boolean reviewEligible,String requestHash,String proofHash,String keyId,long issuedAt,long expiresAt,String signature) implements Serializable {
    public static final String CALLER=ListingRegistrationStoreReceipt.CALLER;
    public static final String READ_OWN="listing.commission.rate.read.own",REQUEST_OWN="listing.commission.rate.request.own",
        READ_STORE="listing.commission.rate.read.store",REVIEW_STORE="listing.commission.rate.review.store",
        READ_SUPERVISOR="listing.commission.rate.read.supervisor",REVIEW_SUPERVISOR="listing.commission.rate.review.supervisor";
    public static final AuthzRpcOperation RPC=AuthzRpcOperation.CHECK_LISTING_COMMISSION_RATE_STORE;
    private static final String DOMAIN="bkanent:auth:listing-commission-rate-store:v1";
    private static final String REVIEW_BASE="/listings/commission-rate-reviews";
    private static final String EMPTY_BODY=AuthzCanonicalHash.bodyHash(new byte[0]);
    private static final int MAX_SECONDS=5;

    public enum Mode {
        READ_OWN,REQUEST_OWN,READ_STORE,REVIEW_STORE,READ_SUPERVISOR,REVIEW_SUPERVISOR,FREEZE_CHECK;
        public boolean own(){return this==READ_OWN||this==REQUEST_OWN;}
        public boolean supervisor(){return this==READ_SUPERVISOR||this==REVIEW_SUPERVISOR;}
        public String operation(){return switch(this){
            case READ_OWN -> ListingCommissionRateStoreReceipt.READ_OWN;
            case REQUEST_OWN -> ListingCommissionRateStoreReceipt.REQUEST_OWN;
            case READ_STORE -> ListingCommissionRateStoreReceipt.READ_STORE;
            case REVIEW_STORE -> ListingCommissionRateStoreReceipt.REVIEW_STORE;
            case READ_SUPERVISOR -> ListingCommissionRateStoreReceipt.READ_SUPERVISOR;
            case REVIEW_SUPERVISOR -> ListingCommissionRateStoreReceipt.REVIEW_SUPERVISOR;
            case FREEZE_CHECK -> throw new IllegalArgumentException("FREEZE_OPERATION_REQUIRES_SOURCE");
        };}
    }
    public enum ApprovalScope { STORE,SUPERVISOR }
    /** 冻结仅验已有真实审批的原审核人和精确主管关系，持久实际提报摘要仍由Listing校验。 */
    public record Approval(ApprovalScope scope,long approverActor,String relationId,Long relationVersion) implements Serializable {
        public Approval{
            AuthzContract.require(scope!=null&&approverActor>0);
            if(scope==ApprovalScope.STORE)AuthzContract.require(relationId==null&&relationVersion==null);
            else AuthzContract.require(uuid(relationId)&&relationVersion!=null&&relationVersion>0);
        }
        private String canonical(){return scope.name()+":"+approverActor+":"+String.valueOf(relationId)+":"+String.valueOf(relationVersion);}
        @Override public String toString(){return "RateApproval[受限]";}
    }
    /** 只为指定申请侧的实际直属上级及关系版本签发；主管的当前组织和任职也属于短证据。 */
    public record SupervisorBinding(String relationId,long relationVersion,long managerActor,long supervisorActor,long companyId,
            long storeOrg,long supervisorMembership,long supervisorOrg,long supervisorOrgRevision,String supervisorOrgType) implements Serializable {
        public SupervisorBinding{
            AuthzContract.require(uuid(relationId)&&relationVersion>0&&managerActor>0&&supervisorActor>0&&managerActor!=supervisorActor
                    &&companyId>0&&storeOrg>0&&supervisorMembership>0&&supervisorOrg>0&&supervisorOrgRevision>0
                    &&("STORE".equals(supervisorOrgType)||"DEPARTMENT".equals(supervisorOrgType)));
        }
        private String canonical(){return String.join(":",relationId,Long.toString(relationVersion),Long.toString(managerActor),Long.toString(supervisorActor),
                Long.toString(companyId),Long.toString(storeOrg),Long.toString(supervisorMembership),Long.toString(supervisorOrg),
                Long.toString(supervisorOrgRevision),supervisorOrgType);}
        @Override public String toString(){return "RateSupervisorBinding[受限]";}
    }
    public record Target(Mode mode,long listingId,String sourceKind,String sourceId,long sourceVersion,String feeSide,
            String proposalId,long version,String proposalHash,long handlerActor,long handlerBroker,long companyId,Approval freezeApproval) implements Serializable {
        public Target {
            AuthzContract.require(mode!=null&&listingId>0&&("DRAFT".equals(sourceKind)||"COLLABORATION".equals(sourceKind))
                    &&uuid(sourceId)&&sourceVersion>0&&("BUYER".equals(feeSide)||"SELLER".equals(feeSide))
                    &&version>=0&&handlerActor>0&&handlerBroker>0&&companyId>0);
            // 未提报默认版只能是0；已持久版本及摘要必须同时在场，不接受半截申请身份。
            if(version==0)AuthzContract.require(mode.own()&&proposalId==null&&proposalHash==null);
            else{AuthzContract.require(uuid(proposalId));AuthzContract.hash(proposalHash);}
            AuthzContract.require((mode==Mode.FREEZE_CHECK)==(freezeApproval!=null));
            if(freezeApproval!=null)AuthzContract.require(freezeApproval.approverActor()!=handlerActor);
        }
        public Target(Mode mode,long listingId,String sourceKind,String sourceId,long sourceVersion,String feeSide,
                String proposalId,long version,String proposalHash,long handlerActor,long handlerBroker,long companyId){
            this(mode,listingId,sourceKind,sourceId,sourceVersion,feeSide,proposalId,version,proposalHash,handlerActor,handlerBroker,companyId,null);
        }
        public String operation(){return mode==Mode.FREEZE_CHECK?("DRAFT".equals(sourceKind)?ListingSingleSigningSubmissionDayStoreReceipt.OPERATION:
                ListingCollaborationRegistrationDayStoreReceipt.OPERATION):mode.operation();}
        private String canonical(){return String.join(":",mode.name(),Long.toString(listingId),sourceKind,sourceId,
            Long.toString(sourceVersion),feeSide,String.valueOf(proposalId),Long.toString(version),String.valueOf(proposalHash),
            Long.toString(handlerActor),Long.toString(handlerBroker),Long.toString(companyId),freezeApproval==null?"null":freezeApproval.canonical());}
        @Override public String toString(){return "ListingCommissionRateTarget[受限]";}
    }
    public ListingCommissionRateStoreReceipt{
        AuthzContract.require(target!=null&&actor>0&&company==target.companyId()&&handlerStore!=null);
        boolean supervisorMode=target.mode().supervisor();
        boolean freeze=target.mode()==Mode.FREEZE_CHECK;
        boolean supervisorRequired=supervisorMode||freeze&&target.freezeApproval().scope()==ApprovalScope.SUPERVISOR;
        AuthzContract.require((supervisor!=null)==supervisorRequired);
        if(supervisor!=null){
            AuthzContract.require(supervisor.managerActor()==target.handlerActor()&&supervisor.companyId()==company
                    &&supervisor.storeOrg()==handlerStore.organization());
            if(supervisorMode)AuthzContract.require(supervisor.supervisorActor()==actor
                    &&("STORE".equals(supervisor.supervisorOrgType())?(operatorStore!=null
                        &&operatorStore.organization()==supervisor.supervisorOrg()&&operatorStore.membership()==supervisor.supervisorMembership()
                        &&operatorStore.mappingVersion()==supervisor.supervisorOrgRevision()):operatorStore==null));
            if(freeze)AuthzContract.require(supervisor.supervisorActor()==target.freezeApproval().approverActor()
                    &&supervisor.relationId().equals(target.freezeApproval().relationId())
                    &&supervisor.relationVersion()==target.freezeApproval().relationVersion());
        }
        if(!supervisorMode)AuthzContract.require(operatorStore!=null);
        if(!supervisorMode&&!freeze)AuthzContract.require(handlerStore.organization()==operatorStore.organization()
                    &&handlerStore.business()==operatorStore.business()&&handlerStore.mappingVersion()==operatorStore.mappingVersion());
        if(target.mode().own())AuthzContract.require(actor==target.handlerActor()&&handlerStore.equals(operatorStore)&&!reviewEligible);
        if(target.mode()==Mode.REVIEW_STORE||target.mode()==Mode.REVIEW_SUPERVISOR)AuthzContract.require(actor!=target.handlerActor()&&reviewEligible);
        if(freeze)AuthzContract.require(reviewEligible);
        AuthzContract.hash(requestHash);AuthzContract.hash(proofHash);AuthzContract.signature(AuthzContract.ALGORITHM,keyId,signature);
        AuthzContract.period(issuedAt,expiresAt,MAX_SECONDS);
    }
    public static String callerHash(Target target,AuthzResponse authorization,RequestBinding original){
        return hash(DOMAIN+"\n"+AuthzCanonicalHash.signedResponseHash(authorization)+"\n"
                +AuthzCanonicalHash.requestBindingHash(original)+"\n"+target.canonical());
    }
    public static void requireOriginal(Target target,AuthzResponse authorization,RequestBinding original,String credentialDigest,Instant now){
        check(target!=null&&authorization!=null&&original!=null&&credentialDigest!=null&&now!=null);
        var c=authorization.context();String source="/listings/"+target.listingId()+"/signing/fee-rates/"+target.sourceKind()+"/"+target.sourceId();
        String detail=REVIEW_BASE+"/"+target.proposalId();String path=original.targetPath();
        boolean matched=switch(target.mode()){
            case READ_OWN -> "GET".equals(original.method())&&(source+"/v1").equals(path)&&original.query().isEmpty();
            case REQUEST_OWN -> "POST".equals(original.method())&&(source+"/"+target.feeSide()+"/request/v1").equals(path)&&original.query().isEmpty();
            case READ_STORE -> "GET".equals(original.method())&&((REVIEW_BASE+"/store/v1").equals(path)&&queueQuery(original)
                    ||(detail+"/v1").equals(path)&&original.query().isEmpty());
            case REVIEW_STORE -> "POST".equals(original.method())&&(detail+"/review/v1").equals(path)&&original.query().isEmpty();
            case READ_SUPERVISOR -> "GET".equals(original.method())&&((REVIEW_BASE+"/supervisor/v1").equals(path)&&queueQuery(original)
                    ||(detail+"/supervisor/v1").equals(path)&&original.query().isEmpty());
            case REVIEW_SUPERVISOR -> "POST".equals(original.method())&&(detail+"/supervisor-review/v1").equals(path)&&original.query().isEmpty();
            case FREEZE_CHECK -> "POST".equals(original.method())&&original.query().isEmpty()&&
                    ("/listings/"+target.listingId()+"/signing/"+("DRAFT".equals(target.sourceKind())?
                        "drafts/"+target.sourceId()+"/submit":"collaborations/"+target.sourceId()+"/registration")).equals(path);

        };
        check(matched&&"gateway".equals(original.callerService())&&CALLER.equals(original.audience())
                &&CALLER.equals(c.audience())&&path.equals(original.originalPath())
                &&("GET".equals(original.method())?EMPTY_BODY.equals(original.bodyHash()):!EMPTY_BODY.equals(original.bodyHash()))
                &&original.runId()==null&&original.sessionId()==null&&c.runId()==null&&c.sessionId()==null
                &&original.requestId().equals(c.requestId())&&original.nonce().equals(c.nonce())&&original.policyDigest().equals(c.policyDigest())
                &&c.requestHash().equals(AuthzCanonicalHash.resolveRequestHashFromDigest(credentialDigest,original))
                &&now.getEpochSecond()>=original.issuedAtEpochSecond()&&now.getEpochSecond()<original.expiresAtEpochSecond()
                &&Long.valueOf(target.companyId()).equals(c.businessIdentities().get(AuthzContract.COMPANY_IDENTITY))
                &&AuthzOperationPolicy.allows(target.operation(),c.allowedOperations(),authorization.snapshot().permissions()));
        if(target.mode()==Mode.REVIEW_STORE||target.mode().supervisor())check(!Long.toString(target.handlerActor()).equals(c.actorId()));
        if(target.mode()==Mode.FREEZE_CHECK&&"COLLABORATION".equals(target.sourceKind()))check(ListingCollaborationRegistrationDayStoreReceipt.permits(authorization));
        if(target.mode().own()||target.mode()==Mode.FREEZE_CHECK&&"DRAFT".equals(target.sourceKind()))check(Long.toString(target.handlerActor()).equals(c.actorId())
                &&Long.valueOf(target.handlerBroker()).equals(c.businessIdentities().get("BROKER")));
    }
    private static boolean queueQuery(RequestBinding original){
        var names=new HashSet<String>();
        for(var q:original.query()){
            if(!names.add(q.name()))return false;
            if("limit".equals(q.name())){
                if(!q.value().matches("[1-9][0-9]{0,2}"))return false;
                if(Integer.parseInt(q.value())>100)return false;
            }else if("before".equals(q.name())){
                if(q.value().isBlank()||q.value().length()>256)return false;
            }else return false;
        }
        return true;
    }
    public static ListingCommissionRateStoreReceipt issue(Target target,AuthzResponse authorization,RequestBinding original,CallerProof proof,
            long actor,long company,Store handlerStore,Store operatorStore,SupervisorBinding supervisor,boolean reviewEligible,Instant now,long authorityDeadline,String keyId,PrivateKey key){
        long second=now.getEpochSecond(),until=Math.min(authorityDeadline,Math.min(second+MAX_SECONDS,deadline(authorization,original,proof)));
        if(until<=second)throw new AuthzException(AuthzErrorCode.EXPIRED);
        var unsigned=new ListingCommissionRateStoreReceipt(target,actor,company,handlerStore,operatorStore,supervisor,reviewEligible,callerHash(target,authorization,original),
             hash(proof.signature()),keyId,second,until,null);
        unsigned.requireBound(authorization,original,proof);
        return new ListingCommissionRateStoreReceipt(target,actor,company,handlerStore,operatorStore,supervisor,reviewEligible,unsigned.requestHash,unsigned.proofHash,keyId,second,until,
             ServiceIdentityCrypto.encodeSignature(ServiceIdentityCrypto.sign(DOMAIN,AuthzContract.ALGORITHM,unsigned.payload(),key)));
    }
    public void verify(Target expected,AuthzResponse authorization,RequestBinding original,String credentialDigest,CallerProof proof,
            Map<String,PublicKey> keys,Instant now){
        var key=keys.get(keyId);
        check(signature!=null&&key!=null&&ServiceIdentityCrypto.verify(DOMAIN,AuthzContract.ALGORITHM,payload(),ServiceIdentityCrypto.decodeSignature(signature),key));
        check(target.equals(expected));requireOriginal(expected,authorization,original,credentialDigest,now);requireBound(authorization,original,proof);
        if(now.getEpochSecond()<issuedAt||now.getEpochSecond()>=expiresAt)throw new AuthzException(AuthzErrorCode.EXPIRED);
    }
    private void requireBound(AuthzResponse authorization,RequestBinding original,CallerProof proof){
        var c=authorization.context();var identities=c.businessIdentities();
        check(CALLER.equals(c.audience())&&CALLER.equals(proof.callerService())&&"auth-service".equals(proof.audience())
                &&RPC==proof.operation()&&requestHash.equals(callerHash(target,authorization,original))&&requestHash.equals(proof.requestHash())
                &&proofHash.equals(hash(proof.signature()))&&issuedAt>=proof.issuedAtEpochSecond()&&expiresAt<=deadline(authorization,original,proof)
                &&Long.toString(actor).equals(c.actorId())&&Long.valueOf(company).equals(identities.get(AuthzContract.COMPANY_IDENTITY))
                &&AuthzOperationPolicy.allows(target.operation(),c.allowedOperations(),authorization.snapshot().permissions()));
        if(operatorStore!=null)check(Long.valueOf(operatorStore.organization()).equals(identities.get(AuthzContract.ORG_STORE_IDENTITY))
                &&Long.valueOf(operatorStore.business()).equals(identities.get("STORE")));
        else check(supervisor!=null&&target.mode().supervisor()&&"DEPARTMENT".equals(supervisor.supervisorOrgType())
                &&Long.valueOf(supervisor.supervisorOrg()).equals(identities.get(AuthzContract.DEPARTMENT_IDENTITY)));
        if(target.mode()==Mode.FREEZE_CHECK&&"COLLABORATION".equals(target.sourceKind()))
            check(ListingCollaborationRegistrationDayStoreReceipt.permits(authorization));
        if(target.mode().own()||target.mode()==Mode.FREEZE_CHECK&&"DRAFT".equals(target.sourceKind()))
            check(Long.valueOf(target.handlerBroker()).equals(identities.get("BROKER")));
    }
    private static long deadline(AuthzResponse a,RequestBinding original,CallerProof proof){
        return Math.min(original.expiresAtEpochSecond(),Math.min(proof.expiresAtEpochSecond(),
                AuthzDeadlines.effectiveDeadline(a.context(),a.snapshot(),a.freshness())));
    }
    private byte[] payload(){return String.join("\n",keyId,requestHash,proofHash,Long.toString(issuedAt),Long.toString(expiresAt),
            Long.toString(actor),Long.toString(company),store(handlerStore),operatorStore==null?"null":store(operatorStore),supervisor==null?"null":supervisor.canonical(),Boolean.toString(reviewEligible),target.canonical()).getBytes(StandardCharsets.US_ASCII);}
    private static String store(Store s){return s.membership()+":"+s.organization()+":"+s.business()+":"+s.mappingVersion();}
    private static String hash(String s){return AuthzCanonicalHash.bodyHash(s.getBytes(StandardCharsets.US_ASCII));}
    private static boolean uuid(String s){try{return s!=null&&UUID.fromString(s).toString().equals(s);}catch(IllegalArgumentException ex){return false;}}
    private static void check(boolean ok){AuthzContract.check(ok,AuthzErrorCode.PERMISSION_DENIED);}
    @Override public String toString(){return "ListingCommissionRateStoreReceipt[受限]";}
}
