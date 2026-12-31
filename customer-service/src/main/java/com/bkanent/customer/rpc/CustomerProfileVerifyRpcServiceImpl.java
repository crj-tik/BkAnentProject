package com.bkanent.customer.rpc;

import com.bkanent.common.authz.AuthzResponse;
import com.bkanent.common.listing.StudioListingApplication;
import com.bkanent.common.rag.ListingOwnerBindingVerifyRequest;
import com.bkanent.common.rag.ListingApprovalOwnerCheckRequest;
import com.bkanent.common.rpc.ListingApprovalOwnerCheckReceipt;
import com.bkanent.common.rag.ListingRegistrationOwnerVerifyRequest;
import com.bkanent.common.rag.ListingSubmissionOwnerVerifyRequest;
import com.bkanent.common.rag.RagCanonicalHash;
import com.bkanent.common.rag.RagErrorCode;
import com.bkanent.common.rag.RagException;
import com.bkanent.common.rpc.ListingSubmissionOwnerVerifyReceipt;
import com.bkanent.common.rpc.CustomerProfileVerifyResponse;
import com.bkanent.common.rpc.CustomerProfileVerifyRpcService;
import com.bkanent.common.rag.RagAuthEnvelope;
import com.bkanent.common.rag.RagContextAuthorizedCustomerProfileVerifyRequest;
import com.bkanent.customer.entity.CustomerEntity;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.bkanent.customer.service.CustomerDomainService;
import org.apache.dubbo.config.annotation.DubboService;

import java.time.ZoneId;

/**
 * Listing→Customer 卖方档案验证 RPC 提供方。
 *
 * <p>NOT_FOUND / NOT_ACCESSIBLE / INVALID_PROFILE_TYPE 是正常返回值（不抛异常），
 * 仅验签或上下文失败才抛出 RagException；档案事实只来自本地真源，
 * 不以请求字段推断归属。旧只读协议仅验证本人源；跨经办引用必须走新版房源命令，
 * 由该命令独立核验当前角色、公司与正式业主证据。
 */
@DubboService(serialization = "fastjson2ctor", preferSerialization = "fastjson2ctor")
@org.springframework.transaction.annotation.Transactional(readOnly=true,isolation=org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
public class CustomerProfileVerifyRpcServiceImpl implements CustomerProfileVerifyRpcService {

    private com.bkanent.customer.service.CustomerHrCaseBusinessFence caseFence;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void bindHrCaseFence(com.bkanent.customer.service.CustomerHrCaseBusinessFence fence) { this.caseFence=fence; }

    private com.bkanent.customer.service.CustomerIdentityAttestationService formalOwners;
    @org.springframework.beans.factory.annotation.Autowired
    void bindFormalOwners(com.bkanent.customer.service.CustomerIdentityAttestationService service) {formalOwners=service;}

    private final CustomerRpcIdentity identity;
    private final CustomerDomainService customerDomainService;

    public CustomerProfileVerifyRpcServiceImpl(CustomerRpcIdentity identity,
                                               CustomerDomainService customerDomainService) {
        this.identity = identity;
        this.customerDomainService = customerDomainService;
    }

    @Override
    public CustomerProfileVerifyResponse verifyOwnerProfileContext(
            RagContextAuthorizedCustomerProfileVerifyRequest request, RagAuthEnvelope authentication) {
        CustomerRpcIdentity.VerifiedProfileCaller caller = identity.verifyOwnerProfileCaller(request, authentication);
        CustomerEntity profile = customerDomainService.getById(request.request().customerId());
        if (profile == null) {
            return notVerified(request, CustomerProfileVerifyResponse.NOT_FOUND);
        }
        // 旧请求不能证明实际房源命令；即使有客户全读权限，也不能借此核验他人档案。
        // 优先采用明确的源档负责人，存量空负责人仅按签名经纪身份回退。
        boolean ownerMatches = profile.getOwnerUserId() != null
                ? profile.getOwnerUserId().equals(caller.actorUserId())
                : caller.brokerId() != null && caller.brokerId().equals(profile.getBrokerId());
        if (!ownerMatches) {
            return notVerified(request, CustomerProfileVerifyResponse.NOT_ACCESSIBLE);
        }
        try { if (caseFence!=null) caseFence.profile(profile.getId(),profile.getOwnerUserId(),profile.getBrokerId()); }
        catch (com.bkanent.common.authz.AuthzException pending) { return notVerified(request,CustomerProfileVerifyResponse.NOT_ACCESSIBLE); }
        if (profile.getProfileType() == null
                || !request.request().expectedProfileType().equalsIgnoreCase(profile.getProfileType())) {
            return notVerified(request, CustomerProfileVerifyResponse.INVALID_PROFILE_TYPE);
        }
        if(!actualSourceRole(profile)) return notVerified(request,CustomerProfileVerifyResponse.NOT_ACCESSIBLE);
        return new CustomerProfileVerifyResponse(request.request().requestId(),
                CustomerProfileVerifyResponse.VERIFIED, profile.getId(), profile.getProfileType(),
                profile.getBrokerId(), epochSecond(profile.getUpdatedAt()));
    }

    @Override
    public StudioListingApplication.OwnerReply verifyStudioListingApplicationOwner(
            StudioListingApplication.OwnerCheck request, RagAuthEnvelope outer, StudioListingApplication.Delegation delegation) {
        return identity.studioSubmissionCaller(request, outer, delegation, caller -> {
            // 与直接送审共用同一次权威档案读取、正式 OWNER 角色、经办范围、身份修订及交接围栏。
            var result = currentListingOwner(ListingSubmissionOwnerVerifyRequest.VERSION, request.requestId(), request.ownerCustomerId(),
                    true, caller, outer, delegation.ingress());
            boolean verified = result.result() == ListingSubmissionOwnerVerifyReceipt.Result.VERIFIED;
            Long revision = result.ownerIdentityRevision();
            return new StudioListingApplication.OwnerReply(verified, revision,
                    identity.signStudioOwnerResult(request, outer, verified, revision));
        });
    }

    @Override
    public ListingSubmissionOwnerVerifyReceipt verifyForListingSubmission(ListingSubmissionOwnerVerifyRequest request,
                                                                         RagAuthEnvelope authentication,
                                                                         AuthzResponse authorization) {
        if (request == null) throw new RagException(RagErrorCode.AUTHENTICATION_FAILED);
        return verifyListingCommand(request.contractVersion(), request.requestId(), request.ownerCustomerId(),
                request.authorizationEvidenceHash(), RagCanonicalHash.requestHash(request),
                ListingSubmissionOwnerVerifyRequest.SUBMIT_OPERATION, authentication, authorization);
    }

    @Override
    public ListingApprovalOwnerCheckReceipt verifyForListingApprovalOwner(ListingApprovalOwnerCheckRequest request,
                                                                           RagAuthEnvelope authentication,
                                                                           AuthzResponse authorization) {
        if (request == null) throw new RagException(RagErrorCode.AUTHENTICATION_FAILED);
        identity.verifyListingApprovalOwnerCaller(request, authentication, authorization);
        boolean matches;
        try {
            // 不加载档案字段；缺失、删除、身份修订不一致统一不匹配。
            matches = customerDomainService.count(new QueryWrapper<CustomerEntity>()
                    .eq("id", request.ownerCustomerId()).eq("profile_type", "OWNER")
                    .eq("deleted", 0).eq("identity_revision", request.ownerIdentityRevision())
                    // 原签名审核对象仍是原源档；实际角色真源与主档同一次读取，不用人员其他角色放行。
                    .apply("EXISTS (SELECT 1 FROM customer_profile_role r WHERE r.profile_id=customer_profile.id AND r.role_code='OWNER' "
                            +"AND (r.owner_user_id=customer_profile.owner_user_id OR (r.owner_user_id IS NULL AND customer_profile.owner_user_id IS NULL)) "
                            +"AND (r.broker_id=customer_profile.broker_id OR (r.broker_id IS NULL AND customer_profile.broker_id IS NULL)) AND r.role_version>=1)")
                    .apply("(SELECT COUNT(*) FROM customer_profile_role r WHERE r.profile_id=customer_profile.id)=1")) == 1;
        } catch (RuntimeException unavailable) {
            throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
        }
        return new ListingApprovalOwnerCheckReceipt(matches, identity.signListingApprovalOwnerResult(authentication, matches));
    }

    @Override
    public ListingSubmissionOwnerVerifyReceipt verifyForListingOwnerBinding(ListingOwnerBindingVerifyRequest request,
                                                                           RagAuthEnvelope authentication,
                                                                           AuthzResponse authorization) {
        if (request == null) throw new RagException(RagErrorCode.AUTHENTICATION_FAILED);
        return verifyListingCommand(request.contractVersion(), request.requestId(), request.ownerCustomerId(),
                request.authorizationEvidenceHash(), RagCanonicalHash.requestHash(request),
                ListingOwnerBindingVerifyRequest.OPERATION, authentication, authorization);
    }

    @Override
    public ListingSubmissionOwnerVerifyReceipt verifyForListingRegistration(ListingRegistrationOwnerVerifyRequest request,
                                                                           RagAuthEnvelope authentication,
                                                                           AuthzResponse authorization) {
        if (request == null) throw new RagException(RagErrorCode.AUTHENTICATION_FAILED);
        return verifyListingCommand(request.contractVersion(), request.requestId(), request.ownerCustomerId(),
                request.authorizationEvidenceHash(), RagCanonicalHash.requestHash(request),
                ListingRegistrationOwnerVerifyRequest.OPERATION, authentication, authorization);
    }

    @Override
    public com.bkanent.common.rpc.ListingFormalOwnerVerifyReceipt verifyForListingFormalOwner(
            com.bkanent.common.rag.ListingFormalOwnerVerifyRequest request,RagAuthEnvelope authentication,AuthzResponse authorization) {
        if(request==null) throw new RagException(RagErrorCode.AUTHENTICATION_FAILED);
        var ordinary=verifyListingCommand(ListingSubmissionOwnerVerifyRequest.VERSION,request.requestId(),request.ownerCustomerId(),
                request.authorizationEvidenceHash(),RagCanonicalHash.requestHash(request),request.operation(),authentication,authorization);
        if(authorization.context().companyId()==null || authorization.context().companyId()!=request.companyId())
            throw new RagException(RagErrorCode.FORBIDDEN);
        boolean accessible=ordinary.result()==ListingSubmissionOwnerVerifyReceipt.Result.VERIFIED;
        com.bkanent.customer.service.CustomerIdentityAttestationService.FormalOwnerSourceEvidence evidence=null;
        if(accessible) {
            if(formalOwners==null) throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
            try {evidence=formalOwners.currentFormalOwnerSourceEvidence(request.ownerCustomerId(),request.companyId());}
            catch(com.bkanent.common.authz.AuthzException failure) {
                throw new RagException(failure.code()==com.bkanent.common.authz.AuthzErrorCode.PERMISSION_DENIED?
                        RagErrorCode.FORBIDDEN:RagErrorCode.DEPENDENCY_UNAVAILABLE);
            }
        }
        String proof=evidence==null?null:evidence.attestationRef();
        Long sourceRevision=evidence==null?null:evidence.identityRevision();
        return new com.bkanent.common.rpc.ListingFormalOwnerVerifyReceipt(accessible,proof,sourceRevision,
                identity.signListingFormalOwnerResult(authentication,accessible,proof,sourceRevision));
    }

    @Override
    public com.bkanent.common.interview.OwnerTradeInterview.OwnerReply verifyOwnerTradeInterview(
        com.bkanent.common.interview.OwnerTradeInterview.OwnerRequest request,RagAuthEnvelope authentication,AuthzResponse authorization){
        return currentOwnerTrade(request,authentication,authorization,null);
    }
    @Override
    public com.bkanent.common.interview.OwnerTradeInterview.OwnerReply verifyStudioOwnerTradeSource(
        com.bkanent.common.interview.OwnerTradeInterview.OwnerRequest request,RagAuthEnvelope authentication,AuthzResponse authorization,com.bkanent.common.interview.StudioOwnerTrade.Access access){
        if(access==null)throw new RagException(RagErrorCode.FORBIDDEN);
        return currentOwnerTrade(request,authentication,authorization,access);
    }
    private com.bkanent.common.interview.OwnerTradeInterview.OwnerReply currentOwnerTrade(
        com.bkanent.common.interview.OwnerTradeInterview.OwnerRequest request,RagAuthEnvelope authentication,AuthzResponse authorization,com.bkanent.common.interview.StudioOwnerTrade.Access access){
        boolean verified=identity.ownerTradeInterview(request,authentication,authorization,access,()->{
            if(formalOwners==null)throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
            try{
                // 先核原具体业主档及当下本人归属。手机号、同名及另一客户角色都不能替代。
                var profile=customerDomainService.getOne(new QueryWrapper<CustomerEntity>()
                        .select("id","profile_type","owner_user_id","broker_id","deleted","identity_revision")
                        .eq("id",request.ownerProfileId()));
                if(profile==null||!Long.valueOf(request.ownerProfileId()).equals(profile.getId())
                    ||!"OWNER".equals(profile.getProfileType())||!Integer.valueOf(0).equals(profile.getDeleted()))return false;
                long actor=com.bkanent.common.authz.AuthzRequestScope.actorId(),broker=com.bkanent.common.authz.AuthzRequestScope.requireBrokerIdentity();
                if(profile.getOwnerUserId()!=null?!Long.valueOf(actor).equals(profile.getOwnerUserId()):!Long.valueOf(broker).equals(profile.getBrokerId()))return false;
                if(!actualSourceRole(profile))return false;
                if(caseFence!=null)caseFence.profile(profile.getId(),profile.getOwnerUserId(),profile.getBrokerId());
                var proof=formalOwners.currentFormalOwnerSourceEvidence(request.ownerProfileId(),request.companyId());
                // 当前身份证据改变须重新作真实身份核验，不以相同名字或原交易旧证明猜测。
                return proof!=null&&request.expectedAttestationId().equals(proof.attestationRef())
                    &&request.expectedIdentityRevision()==proof.identityRevision();
            }catch(com.bkanent.common.authz.AuthzException denied){
                if(denied.code()==com.bkanent.common.authz.AuthzErrorCode.PERMISSION_DENIED)return false;
                throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
            }catch(RagException e){throw e;}catch(RuntimeException unavailable){throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);}
        });
        return new com.bkanent.common.interview.OwnerTradeInterview.OwnerReply(verified,identity.signOwnerTradeInterview(authentication,verified));
    }

    private ListingSubmissionOwnerVerifyReceipt verifyListingCommand(int version, String requestId, long ownerId,
            String evidenceHash, String requestHash, String operation, RagAuthEnvelope authentication,
            AuthzResponse authorization) {
        var caller = identity.verifyListingCommandCaller(requestId, requestHash, evidenceHash,
                operation, authentication, authorization);
        return currentListingOwner(version, requestId, ownerId, ListingSubmissionOwnerVerifyRequest.SUBMIT_OPERATION.equals(operation),
                caller, authentication, authorization);
    }

    private ListingSubmissionOwnerVerifyReceipt currentListingOwner(int version, String requestId, long ownerId,
            boolean submission, CustomerRpcIdentity.VerifiedProfileCaller caller, RagAuthEnvelope authentication,
            AuthzResponse authorization) {
        CustomerEntity profile;
        try {
            // 同一次权威档案读取返回身份修订和归属，不能用时间戳或者二次读取拼接版本。
            profile = submission ? customerDomainService.getOne(new QueryWrapper<CustomerEntity>()
                    .select("id", "profile_type", "owner_user_id", "broker_id", "deleted", "identity_revision")
                    .eq("id", ownerId)) : customerDomainService.getById(ownerId);
        } catch (RuntimeException unavailable) {
            // Do not serialize SQL or profile diagnostics to the caller.
            throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
        }
        boolean validOwner = profile != null && Long.valueOf(ownerId).equals(profile.getId())
                && Integer.valueOf(0).equals(profile.getDeleted()) && "OWNER".equals(profile.getProfileType());
        boolean own = validOwner && (profile.getOwnerUserId() != null
                ? profile.getOwnerUserId().equals(caller.actorUserId())
                : caller.brokerId() != null && caller.brokerId().equals(profile.getBrokerId()));
        boolean verified = own;
        // 跨经办人只引用有权房源命令所需的同公司正式业主源，不改变负责人，也不能用全读代替签约资格。
        if (validOwner && !own && caller.businessWide()) {
            Long company=authorization.context().companyId();
            if (company != null && company > 0) {
                if (formalOwners == null) throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
                try {
                    var evidence=formalOwners.currentFormalOwnerSourceEvidence(ownerId,company);
                    verified=evidence!=null && evidence.attestationRef()!=null && !evidence.attestationRef().isBlank()
                            && profile.getIdentityRevision()!=null && evidence.identityRevision()==profile.getIdentityRevision();
                } catch (com.bkanent.common.authz.AuthzException failure) {
                    if (failure.code()!=com.bkanent.common.authz.AuthzErrorCode.PERMISSION_DENIED)
                        throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
                    verified=false;
                }
            }
        }
        if (verified) verified=actualSourceRole(profile);
        if (verified && caseFence!=null) try { caseFence.profile(profile.getId(),profile.getOwnerUserId(),profile.getBrokerId()); }
            catch (com.bkanent.common.authz.AuthzException pending) { throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE); }
        if (verified && submission && (profile.getIdentityRevision() == null || profile.getIdentityRevision() < 0)) {
            throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
        }
        if (java.time.Instant.now().getEpochSecond() >= authentication.expiresAtEpochSecond()) {
            throw new RagException(RagErrorCode.AUTHENTICATION_EXPIRED);
        }
        return new ListingSubmissionOwnerVerifyReceipt(version, requestId,
                authentication.requestHash(), verified ? ListingSubmissionOwnerVerifyReceipt.Result.VERIFIED
                        : ListingSubmissionOwnerVerifyReceipt.Result.UNAVAILABLE,
                verified ? authentication.expiresAtEpochSecond() : 0,
                verified && submission ? profile.getIdentityRevision() : null);
    }

    private boolean actualSourceRole(CustomerEntity profile) {
        // 原具体业主源独立核权；同一个 Person 的买方身份或别的经纪来源不能替代当前要求的 OWNER。
        try { customerDomainService.assertCurrentProfileRole(profile); return true; }
        catch(com.bkanent.common.authz.AuthzException invalid) { return false; }
        catch(RuntimeException unavailable) { throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE); }
    }

    private static CustomerProfileVerifyResponse notVerified(
            RagContextAuthorizedCustomerProfileVerifyRequest request, String result) {
        return new CustomerProfileVerifyResponse(request.request().requestId(), result,
                null, null, null, null);
    }

    private static Long epochSecond(java.time.LocalDateTime updatedAt) {
        return updatedAt == null ? null : updatedAt.atZone(ZoneId.systemDefault()).toEpochSecond();
    }
}
