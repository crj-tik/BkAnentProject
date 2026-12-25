package com.bkanent.customer.rpc;

import com.bkanent.common.authz.AuthzResponse;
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
 * 不以请求字段推断归属。业务管理员（customer.read.all）放行任意档案，
 * 非管理员要求档案 brokerId 与当前 BROKER 映射一致。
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
        try { if (caseFence!=null) caseFence.profile(profile.getId(),profile.getOwnerUserId(),profile.getBrokerId()); }
        catch (com.bkanent.common.authz.AuthzException pending) { return notVerified(request,CustomerProfileVerifyResponse.NOT_ACCESSIBLE); }
        if (profile.getProfileType() == null
                || !request.request().expectedProfileType().equalsIgnoreCase(profile.getProfileType())) {
            return notVerified(request, CustomerProfileVerifyResponse.INVALID_PROFILE_TYPE);
        }
        boolean ownerMatches = profile.getOwnerUserId() != null
                ? profile.getOwnerUserId().equals(caller.actorUserId())
                : caller.brokerId() != null && caller.brokerId().equals(profile.getBrokerId());
        if (!caller.businessWide() && !ownerMatches) {
            return notVerified(request, CustomerProfileVerifyResponse.NOT_ACCESSIBLE);
        }
        if(!actualSourceRole(profile)) return notVerified(request,CustomerProfileVerifyResponse.NOT_ACCESSIBLE);
        return new CustomerProfileVerifyResponse(request.request().requestId(),
                CustomerProfileVerifyResponse.VERIFIED, profile.getId(), profile.getProfileType(),
                profile.getBrokerId(), epochSecond(profile.getUpdatedAt()));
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

    private ListingSubmissionOwnerVerifyReceipt verifyListingCommand(int version, String requestId, long ownerId,
            String evidenceHash, String requestHash, String operation, RagAuthEnvelope authentication,
            AuthzResponse authorization) {
        var caller = identity.verifyListingCommandCaller(requestId, requestHash, evidenceHash,
                operation, authentication, authorization);
        boolean submission = ListingSubmissionOwnerVerifyRequest.SUBMIT_OPERATION.equals(operation);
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
        boolean verified = profile != null && Long.valueOf(ownerId).equals(profile.getId())
                && Integer.valueOf(0).equals(profile.getDeleted()) && "OWNER".equals(profile.getProfileType())
                && (caller.businessWide() || (profile.getOwnerUserId() != null
                    ? profile.getOwnerUserId().equals(caller.actorUserId())
                    : caller.brokerId() != null && caller.brokerId().equals(profile.getBrokerId())));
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
