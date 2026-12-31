package com.bkanent.customer.rpc;

import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.listing.StudioListingApplication;
import com.bkanent.common.authz.AuthzDeadlines;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.authz.AuthzResponse;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzFreshness;
import com.bkanent.common.authz.AuthzSignature;
import com.bkanent.common.authz.AuthorizationContext;
import com.bkanent.common.authz.SigningRegistrationQualification;
import com.bkanent.common.authz.SigningBrokerPair;
import com.bkanent.common.rag.RagActorMode;
import com.bkanent.common.rag.ListingApprovalOwnerCheckRequest;
import com.bkanent.common.rag.RagCanonicalHash;
import com.bkanent.common.rag.RagAuthEnvelope;
import com.bkanent.common.rag.RagContextAuthorizedCustomerProfileVerifyRequest;
import com.bkanent.common.rag.RagErrorCode;
import com.bkanent.common.rag.RagException;
import com.bkanent.common.rag.RagOperation;
import com.bkanent.common.rag.RagRequestSigner;
import com.bkanent.common.rag.RagSigningKey;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.customer.config.CustomerAuthorizationProperties;
import com.bkanent.customer.config.CustomerProfileVerifyProperties;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.PublicKey;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * Customer 侧受权 RPC 身份验证器，等价于 listing 侧
 * {@code ListingRagIdentity.verifyAuthorizedOperationContext}：
 * 验证 Listing→Customer 卖方档案验证请求的 RagAuthEnvelope 服务签名与 Auth 签名执行上下文。
 *
 * <p>上下文受众接受可信调用方服务名（listing-master-service 的网关入口绑定上下文）
 * 或 agent-service（A2A 运行上下文），与 listing 侧
 * {@code verifyAuthorizedBusinessSourceContext} 的跨服务转发验签模式保持一致；
 * 请求类型自身已强制 runId/sessionId 非空，未绑定上下文无法构造请求。
 */
@Service
public class CustomerRpcIdentity {

    /**
     * 本服务名称，作为入站 envelope 的受众。
     */
    public static final String SERVICE = "customer-service";

    /**
     * A2A 父服务受众。
     */
    public static final String A2A_PARENT_SERVICE = "agent-service";

    /**
     * 跨域档案读取操作。
     */
    public static final String OWN_OPERATION = "customer.read";

    /**
     * 业务全量读取操作。
     */
    public static final String BUSINESS_WIDE_OPERATION = "customer.read.all";

    private static final Set<RagOperation> CALLER_OPERATIONS =
            Set.of(RagOperation.SEARCH, RagOperation.READ, RagOperation.SUBMIT);

    private final CustomerProfileVerifyProperties properties;
    private final CustomerAuthorizationProperties authorizationProperties;

    public CustomerRpcIdentity(CustomerProfileVerifyProperties properties,
                               CustomerAuthorizationProperties authorizationProperties) {
        this.properties = properties;
        this.authorizationProperties = authorizationProperties;
    }

    /**
     * 验证 Listing 转发的卖方档案验证上下文，返回可信操作人事实；
     * 验签或上下文失败时抛出 RagException，由调用方失败关闭。
     */
    public VerifiedProfileCaller verifyOwnerProfileCaller(RagContextAuthorizedCustomerProfileVerifyRequest request,
                                                          RagAuthEnvelope envelope) {
        try {
            if (request == null || envelope == null) {
                throw new AuthzException(AuthzErrorCode.AUTHENTICATION_REQUIRED);
            }
            Map<String, PublicKey> authorityKeys = decodedAuthorityPublicKeys();
            if (authorityKeys.isEmpty()) {
                throw new AuthzException(AuthzErrorCode.AUTHENTICATION_REQUIRED);
            }
            CustomerProfileVerifyProperties.TrustedCaller caller = trustedCaller(envelope);
            verifyCaller(request, envelope, caller);
            AuthorizationContext context = request.authorizationContext();
            AuthzFreshness freshness = request.freshness();
            long now = Instant.now().getEpochSecond();
            if (envelope.actorMode() != RagActorMode.USER
                    || !(caller.getCallerService().equals(context.audience())
                        || A2A_PARENT_SERVICE.equals(context.audience()))
                    || !context.actorId().equals(envelope.actorId())
                    || !context.actorId().equals(freshness.userId())
                    || context.permissionRevision() != freshness.permissionRevision()
                    || context.credentialEpoch() != freshness.credentialEpoch()
                    || !context.permissionHash().equals(freshness.permissionHash())
                    || context.runId() == null || context.sessionId() == null
                    || context.issuedAtEpochSecond() < freshness.checkedAtEpochSecond()
                    || envelope.expiresAtEpochSecond() > context.expiresAtEpochSecond()
                    || envelope.expiresAtEpochSecond() > context.runHardDeadlineEpochSecond()
                    || envelope.expiresAtEpochSecond() > freshness.notAfterEpochSecond()) {
                throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
            }
            AuthzSignature.verifyContext(context, context.audience(), authorityKeys, Instant.ofEpochSecond(now));
            AuthzSignature.verifyFreshness(freshness, authorityKeys, Instant.ofEpochSecond(now));
            boolean businessWide = context.allowedOperations().contains(BUSINESS_WIDE_OPERATION);
            String operation = businessWide ? BUSINESS_WIDE_OPERATION : OWN_OPERATION;
            if (!context.allowedOperations().contains(operation)) {
                throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
            }
            // 旧协议只确认签名读权限和身份。提供方必须独立核实本人归属；
            // 明确负责人缺失时才使用签名 BROKER 映射，不将全读视为跨经办命令证明。
            Long brokerId = context.businessIdentities().get("BROKER");
            return new VerifiedProfileCaller(Long.parseLong(context.actorId()), businessWide, brokerId);
        } catch (AuthzException failure) {
            throw toRagException(failure);
        }
    }

    @org.springframework.beans.factory.annotation.Value("${customer.studio.v3.enabled:false}")
    private boolean studioV3;
    void setStudioV3(boolean enabled) { this.studioV3 = enabled; }

    <T> T studioSubmissionCaller(StudioListingApplication.OwnerCheck check, RagAuthEnvelope outer,
                                 StudioListingApplication.Delegation delegation,
                                 java.util.function.Function<VerifiedProfileCaller,T> action) {
        try {
            if (!studioV3 || !authorizationProperties.isEnabled())
                throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
            if (check == null || delegation == null || outer == null || outer.keyId() == null
                    || outer.actorMode() != RagActorMode.USER || !StudioListingApplication.LISTING.equals(outer.callerService()))
                throw new AuthzException(AuthzErrorCode.AUTHENTICATION_FAILED);
            var peer = trustedCaller(outer);
            if (!StudioListingApplication.LISTING.equals(peer.getCallerService())) throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
            Instant now = Instant.now();
            // Listing 的服务签名只证明当前具体业主和房源命令来自 Listing，不授予任何用户权限。
            RagRequestSigner.verify(outer, check.digest(), SERVICE, RagOperation.READ, check.requestId(), null,
                    new RagSigningKey(outer.keyId(), StudioListingApplication.LISTING, null, Set.of(RagOperation.READ),
                            peer.getSecret().getBytes(StandardCharsets.UTF_8)), now);
            var authority = decodedAuthorityPublicKeys();
            delegation.verify(check.command(), authority, now);
            var ctx = delegation.bound().context();
            // 当前管理行读取须在本次专用委托签发之后，签发前准备的业主查询不可补票。
            if (!ctx.actorId().equals(outer.actorId()) || outer.issuedAtEpochSecond() < delegation.issuerProof().issued()
                    || outer.expiresAtEpochSecond() > delegation.deadline()) throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);

            // 只在精确委托通过后取原入口已授权的客户读范围，不能用经纪身份、服务签名或本单写权限代替。
            try (var ignored = AuthzRequestScope.verifyAndOpenForwarded(delegation.ingress(), StudioListingApplication.AGENT, authority, now)) {
                AuthzRequestScope.requireOperation(StudioListingApplication.OPERATION);
                boolean wide = AuthzRequestScope.hasOperation(BUSINESS_WIDE_OPERATION);
                if (!wide) AuthzRequestScope.requireOperation(OWN_OPERATION);
                return action.apply(new VerifiedProfileCaller(AuthzRequestScope.actorId(), wide, AuthzRequestScope.requireBrokerIdentity()));
            }
        } catch (AuthzException failure) { throw toRagException(failure); }
    }

    RagAuthEnvelope signStudioOwnerResult(StudioListingApplication.OwnerCheck check, RagAuthEnvelope outer,
                                          boolean verified, Long revision) {
        long now = Instant.now().getEpochSecond();
        if (now >= outer.expiresAtEpochSecond()) throw new RagException(RagErrorCode.AUTHENTICATION_EXPIRED);
        return RagRequestSigner.sign(new RagAuthEnvelope(1, outer.keyId(), StudioListingApplication.LISTING, SERVICE,
                RagOperation.READ, check.requestId(), StudioListingApplication.ownerResponseDigest(check, verified, revision),
                RagActorMode.USER, outer.actorId(), now, outer.expiresAtEpochSecond(), null, null),
                trustedCaller(outer).getSecret().getBytes(StandardCharsets.UTF_8));
    }

    /** Listing 管理命令的 v2 核验。操作码由调用此方法的 RPC 提供方固定。 */
    VerifiedProfileCaller verifyListingCommandCaller(String requestId, String requestHash, String evidenceHash,
                                                     String operation, RagAuthEnvelope envelope,
                                                     AuthzResponse authorization) {
        return verifyListingCommandCaller(requestId, requestHash, evidenceHash, operation, null, envelope, authorization);
    }

    VerifiedProfileCaller verifyListingCommandCaller(String requestId, String requestHash, String evidenceHash,
                                                     String operation, String additionallyRequiredOperation,
                                                     RagAuthEnvelope envelope, AuthzResponse authorization) {
        return verifiedListingCommand(requestId, requestHash, evidenceHash, operation, envelope, authorization, () -> {
            if (additionallyRequiredOperation != null) AuthzRequestScope.requireOperation(additionallyRequiredOperation);
            boolean hasWideRead = AuthzRequestScope.hasOperation(BUSINESS_WIDE_OPERATION);
            if (!hasWideRead) AuthzRequestScope.requireOperation(OWN_OPERATION);
            return new VerifiedProfileCaller(AuthzRequestScope.actorId(), hasWideRead,
                    AuthzRequestScope.businessIdentity("BROKER"));
        });
    }

    void verifyListingApprovalOwnerCaller(ListingApprovalOwnerCheckRequest request, RagAuthEnvelope envelope,
                                         AuthzResponse authorization) {
        verifiedListingCommand(request.requestId(), RagCanonicalHash.requestHash(request), request.authorizationEvidenceHash(),
                ListingApprovalOwnerCheckRequest.REVIEW_OPERATION, envelope, authorization, () -> {
                    // 双签只授权确定公司内的这次审核比对；不转换为 Customer 的一般档案读。
                    Long company = AuthzRequestScope.requireCurrent().context().companyId();
                    if (company == null || company != request.companyId()
                            || envelope.expiresAtEpochSecond() - envelope.issuedAtEpochSecond()
                                > ListingApprovalOwnerCheckRequest.MAX_PROOF_SECONDS) {
                        throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
                    }
                    return true;
                });
    }

    RagAuthEnvelope signListingApprovalOwnerResult(RagAuthEnvelope envelope, boolean matches) {
        long now = Instant.now().getEpochSecond();
        if (now >= envelope.expiresAtEpochSecond()) throw new RagException(RagErrorCode.AUTHENTICATION_EXPIRED);
        return RagRequestSigner.sign(new RagAuthEnvelope(1, envelope.keyId(), envelope.callerService(), SERVICE,
                RagOperation.READ, envelope.requestId(), RagCanonicalHash.listingApprovalOwnerProofHash(envelope.requestHash(), matches),
                RagActorMode.USER, envelope.actorId(), now, envelope.expiresAtEpochSecond(), null, null),
                trustedCaller(envelope).getSecret().getBytes(StandardCharsets.UTF_8));
    }

    RagAuthEnvelope signListingFormalOwnerResult(RagAuthEnvelope envelope,boolean accessible,String proof,Long sourceRevision) {
        long now=Instant.now().getEpochSecond();
        if(now>=envelope.expiresAtEpochSecond()) throw new RagException(RagErrorCode.AUTHENTICATION_EXPIRED);
        return RagRequestSigner.sign(new RagAuthEnvelope(1,envelope.keyId(),envelope.callerService(),SERVICE,
                RagOperation.READ,envelope.requestId(),RagCanonicalHash.listingFormalOwnerProofHash(envelope.requestHash(),accessible,proof,sourceRevision),
                RagActorMode.USER,envelope.actorId(),now,envelope.expiresAtEpochSecond(),null,null),
                trustedCaller(envelope).getSecret().getBytes(StandardCharsets.UTF_8));
    }

    /** Interview 原业主证明窄读：必须为本次已签公司/经办及独立业务权限，不把通用档案读取当成交。 */
    <T> T ownerTradeInterview(com.bkanent.common.interview.OwnerTradeInterview.OwnerRequest request,RagAuthEnvelope envelope,
                              AuthzResponse authorization,Supplier<T> work){
        return ownerTradeInterview(request,envelope,authorization,null,work);
    }
    <T> T ownerTradeInterview(com.bkanent.common.interview.OwnerTradeInterview.OwnerRequest request,RagAuthEnvelope envelope,
                              AuthzResponse authorization,com.bkanent.common.interview.StudioOwnerTrade.Access access,Supplier<T> work){
        final String interview="interview-service";
        try{
            if(request==null||envelope==null||authorization==null||!interview.equals(envelope.callerService())||envelope.actorMode()!=RagActorMode.USER)
                throw new AuthzException(AuthzErrorCode.AUTHENTICATION_FAILED);
            if(!"interview-owner-trade-current".equals(envelope.keyId()))throw new AuthzException(AuthzErrorCode.AUTHENTICATION_FAILED);
            Instant now=Instant.now();
            RagRequestSigner.verify(envelope,access==null?request.hash():access.hash("customer",request.hash()),SERVICE,RagOperation.READ,request.requestId(),null,
                new RagSigningKey(envelope.keyId(),interview,null,Set.of(RagOperation.READ),ownerTradeSecret()),now);
            var ctx=authorization.context();
            String audience=access==null?interview:"agent-service";
            if(access!=null){
                access.verify(authorization,decodedAuthorityPublicKeys(),now);
                if(request.purpose()!=com.bkanent.common.interview.OwnerTradeInterview.Purpose.OPEN||request.ownerProfileId()!=access.target().sellerProfileId()
                    ||!request.sourceRef().equals(access.target().sourceRef())||access.write()&&envelope.expiresAtEpochSecond()>access.delegation().deadline())
                    throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
            }
            if(!audience.equals(ctx.audience())||!ctx.actorId().equals(envelope.actorId())||access==null&&(ctx.runId()!=null||ctx.sessionId()!=null)
                ||!request.authorizationEvidenceHash().equals(AuthzCanonicalHash.signedResponseHash(authorization))
                ||envelope.expiresAtEpochSecond()>AuthzDeadlines.effectiveDeadline(ctx,authorization.snapshot(),authorization.freshness())
                ||envelope.issuedAtEpochSecond()<ctx.issuedAtEpochSecond())throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
            try(var ignored=AuthzRequestScope.verifyAndOpenForwarded(authorization,audience,decodedAuthorityPublicKeys(),now)){
                AuthzRequestScope.requireOperation(request.purpose().operation());
                AuthzRequestScope.requireOperation(com.bkanent.common.interview.OwnerTradeInterview.MATERIAL);
                AuthzRequestScope.requireOperation(com.bkanent.common.interview.OwnerTradeInterview.CUSTOMER_READ);
                if(ctx.companyId()==null||ctx.companyId()!=request.companyId())throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
                AuthzRequestScope.requireBrokerIdentity();
                return work.get();
            }
        }catch(AuthzException e){throw toRagException(e);}
    }
    RagAuthEnvelope signOwnerTradeInterview(RagAuthEnvelope original,boolean verified){
        long now=Instant.now().getEpochSecond();
        if(now>=original.expiresAtEpochSecond())throw new RagException(RagErrorCode.AUTHENTICATION_EXPIRED);
        return RagRequestSigner.sign(new RagAuthEnvelope(1,original.keyId(),original.callerService(),SERVICE,RagOperation.READ,
                original.requestId(),com.bkanent.common.interview.OwnerTradeInterview.ownerProofHash(original.requestHash(),verified),
                RagActorMode.USER,original.actorId(),now,original.expiresAtEpochSecond(),null,null),
                ownerTradeSecret());
    }
    private byte[] ownerTradeSecret(){
        var secret=properties.getOwnerTradeInterviewSecret();
        if(secret==null||secret.getBytes(StandardCharsets.UTF_8).length<32)throw new RagException(RagErrorCode.AUTHENTICATION_FAILED);
        return secret.getBytes(StandardCharsets.UTF_8);
    }

    private <T> T verifiedListingCommand(String requestId, String requestHash, String evidenceHash,
                                         String operation, RagAuthEnvelope envelope, AuthzResponse authorization,
                                         Supplier<T> scope) {
        final String listing = "listing-master-service";
        try {
            if (envelope == null || authorization == null || envelope.keyId() == null) {
                throw new AuthzException(AuthzErrorCode.AUTHENTICATION_REQUIRED);
            }
            var caller = trustedCaller(envelope);
            if (!listing.equals(caller.getCallerService()) || envelope.actorMode() != RagActorMode.USER) {
                throw new AuthzException(AuthzErrorCode.AUTHENTICATION_FAILED);
            }
            Instant now = Instant.now();
            RagRequestSigner.verify(envelope, requestHash, SERVICE, RagOperation.READ,
                    requestId, null, new RagSigningKey(envelope.keyId(), listing, null,
                            Set.of(RagOperation.READ), caller.getSecret().getBytes(StandardCharsets.UTF_8)), now);
            var context = authorization.context();
            if (!evidenceHash.equals(AuthzCanonicalHash.signedResponseHash(authorization))
                    || !context.actorId().equals(envelope.actorId()) || context.runId() != null || context.sessionId() != null) {
                throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
            }
            try (var ignored = AuthzRequestScope.verifyAndOpenForwarded(authorization, listing,
                    decodedAuthorityPublicKeys(), now)) {
                long deadline = AuthzDeadlines.effectiveDeadline(context, authorization.snapshot(), authorization.freshness());
                if (envelope.expiresAtEpochSecond() >= deadline
                        || envelope.issuedAtEpochSecond() < context.issuedAtEpochSecond()) {
                    throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
                }
                AuthzRequestScope.requireOperation(operation);
                return scope.get();
            }
        } catch (AuthzException failure) {
            throw toRagException(failure);
        }
    }

    VerifiedProfileCaller verifyRegistrationQualification(SigningRegistrationQualification.Request request,
            SigningRegistrationQualification.Grant grant, RagAuthEnvelope envelope, AuthzResponse authorization) {
        if (request == null || grant == null || envelope == null || authorization == null) {
            throw new RagException(RagErrorCode.AUTHENTICATION_FAILED);
        }
        var caller = verifyListingCommandCaller(envelope.requestId(),
                SigningRegistrationQualification.customerHash(request, grant, authorization),
                AuthzCanonicalHash.signedResponseHash(authorization), SigningRegistrationQualification.OPERATION,
                SigningRegistrationQualification.IDENTITY, envelope, authorization);
        try {
            // 仅 Listing 的 HMAC 不足以查对方；还须是 Auth 为原卖方本次确切双侧事实签出的许可。
            var receipt = SigningRegistrationQualification.verifyGrant(request, grant, authorization, decodedAuthorityPublicKeys(), Instant.now());
            if (envelope.expiresAtEpochSecond() > receipt.expiresAtEpochSecond()) {
                throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
            }
            return caller;
        } catch (AuthzException failure) {
            throw toRagException(failure);
        }
    }

    VerifiedProfileCaller verifyCorrectionQualification(SigningRegistrationQualification.CorrectionRequest request,
            SigningRegistrationQualification.Grant grant, RagAuthEnvelope envelope, AuthzResponse authorization) {
        if (request == null || grant == null || envelope == null || authorization == null) {
            throw new RagException(RagErrorCode.AUTHENTICATION_FAILED);
        }
        var caller = verifyListingCommandCaller(envelope.requestId(),
                SigningRegistrationQualification.customerHash(request, grant, authorization),
                AuthzCanonicalHash.signedResponseHash(authorization), SigningRegistrationQualification.RESUBMIT_CORRECTION,
                SigningRegistrationQualification.IDENTITY, envelope, authorization);
        try {
            // 对侧资料只允许在 Auth 签名的同一补正用途内作现时比对。
            var receipt = SigningRegistrationQualification.verifyGrant(request, grant, authorization, decodedAuthorityPublicKeys(), Instant.now());
            if (envelope.expiresAtEpochSecond() > receipt.expiresAtEpochSecond()) {
                throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
            }
            return caller;
        } catch (AuthzException failure) {
            throw toRagException(failure);
        }
    }

    RagAuthEnvelope signRegistrationChecked(RagAuthEnvelope envelope) {
        long now = Instant.now().getEpochSecond();
        if (now >= envelope.expiresAtEpochSecond()) throw new RagException(RagErrorCode.AUTHENTICATION_EXPIRED);
        return RagRequestSigner.sign(new RagAuthEnvelope(1, envelope.keyId(), SigningBrokerPair.LISTING, SERVICE,
                RagOperation.READ, envelope.requestId(), SigningRegistrationQualification.checkedHash(envelope.requestHash()),
                RagActorMode.USER, envelope.actorId(), now, envelope.expiresAtEpochSecond(), null, null),
                trustedCaller(envelope).getSecret().getBytes(StandardCharsets.UTF_8));
    }

    /**
     * 已验证的跨服务操作人事实：actorId、是否业务全量、可信 BROKER 映射。
     */
    public record VerifiedProfileCaller(long actorUserId, boolean businessWide, Long brokerId) {
    }

    /**
     * RagAuthEnvelope HMAC 验签：可信 caller 配置（keyId → 调用方服务与密钥），
     * 密钥缺失或不足 32 字节直接拒绝。
     */
    private void verifyCaller(RagContextAuthorizedCustomerProfileVerifyRequest request,
                              RagAuthEnvelope envelope,
                              CustomerProfileVerifyProperties.TrustedCaller caller) {
        RagRequestSigner.verify(envelope,
                CustomerVerifyContractHash.customerProfileVerifyRequestHash(request),
                SERVICE, RagOperation.READ, request.request().requestId(), null,
                new RagSigningKey(envelope.keyId(), caller.getCallerService(), null, CALLER_OPERATIONS,
                        caller.getSecret().getBytes(StandardCharsets.UTF_8)), Instant.now());
    }

    private CustomerProfileVerifyProperties.TrustedCaller trustedCaller(RagAuthEnvelope envelope) {
        CustomerProfileVerifyProperties.TrustedCaller caller =
                properties.getTrustedCallers().get(envelope.keyId());
        if (caller == null || caller.getCallerService() == null || caller.getCallerService().isBlank()) {
            throw new RagException(RagErrorCode.AUTHENTICATION_FAILED);
        }
        if (caller.getSecret() == null || caller.getSecret().isBlank()
                || caller.getSecret().getBytes(StandardCharsets.UTF_8).length < 32) {
            throw new RagException(RagErrorCode.AUTHENTICATION_FAILED);
        }
        return caller;
    }

    /**
     * Auth 验签公钥（复用入口授权配置），未配置时按空处理并失败关闭。
     */
    private Map<String, PublicKey> decodedAuthorityPublicKeys() {
        if (authorizationProperties.getAuthorityPublicKeys() == null
                || authorizationProperties.getAuthorityPublicKeys().isEmpty()) {
            return Map.of();
        }
        return authorizationProperties.getAuthorityPublicKeys().entrySet().stream()
                .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey,
                        entry -> ServiceIdentityCrypto.decodePublicKey(entry.getValue())));
    }

    private static RagException toRagException(AuthzException failure) {
        RagErrorCode code = switch (failure.code()) {
            case PERMISSION_DENIED -> RagErrorCode.FORBIDDEN;
            case EXPIRED -> RagErrorCode.AUTHENTICATION_EXPIRED;
            case INVALID_ARGUMENT -> RagErrorCode.INVALID_ARGUMENT;
            case AUTHORIZATION_UNAVAILABLE -> RagErrorCode.DEPENDENCY_UNAVAILABLE;
            case CONTEXT_CONFLICT, REPLAY_DETECTED, AUTHENTICATION_REQUIRED, AUTHENTICATION_FAILED ->
                    RagErrorCode.AUTHENTICATION_FAILED;
        };
        return new RagException(code);
    }
}
