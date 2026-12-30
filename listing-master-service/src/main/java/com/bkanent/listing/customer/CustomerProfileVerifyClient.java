package com.bkanent.listing.customer;

import com.bkanent.common.a2a.VerifiedDomainAuthorization;
import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzDeadlines;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.rag.ListingOwnerBindingVerifyRequest;
import com.bkanent.common.rag.ListingApprovalOwnerCheckRequest;
import com.bkanent.common.rag.RagSigningKey;
import java.util.Set;
import com.bkanent.common.rag.ListingRegistrationOwnerVerifyRequest;
import com.bkanent.common.rag.ListingSubmissionOwnerVerifyRequest;
import com.bkanent.common.rag.RagCanonicalHash;
import com.bkanent.common.rpc.ListingSubmissionOwnerVerifyReceipt;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.rag.RagActorMode;
import com.bkanent.common.rag.RagAuthEnvelope;
import com.bkanent.common.rag.RagContextAuthorizedCustomerProfileVerifyRequest;
import com.bkanent.common.rag.RagCustomerProfileVerifyRequest;
import com.bkanent.common.rag.RagErrorCode;
import com.bkanent.common.rag.RagException;
import com.bkanent.common.rag.RagOperation;
import com.bkanent.common.rag.RagRequestSigner;
import com.bkanent.common.rpc.CustomerProfileVerifyResponse;
import com.bkanent.common.rpc.CustomerProfileVerifyRpcService;
import com.bkanent.listing.rag.ListingVerifyContractHash;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;
import java.util.function.BiFunction;

/**
 * CustomerProfileVerifyClient 业主档案验证调用方（listing-master-service→customer-service）。
 * 参照 {@code CampaignListingSnapshotClient} 的 context-authorized 模式：复用既有
 * RagAuthEnvelope 服务签名加用户 Auth 上下文转发，不新增认证协议；
 * 档案不可访问、类型不符或依赖不可用时失败关闭，不以请求字段推断归属。
 */
@Component
public class CustomerProfileVerifyClient {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(CustomerProfileVerifyClient.class);

    /**
     * 常量：AUDIENCE（目标服务）。
     */
    private static final String AUDIENCE = "customer-service";
    /**
     * 常量：CALLER（调用方服务身份）。
     */
    private static final String CALLER = "listing-master-service";
    /**
     * 常量：EXPECTED_PROFILE_TYPE（卖方档案类型）。
     */
    private static final String EXPECTED_PROFILE_TYPE = "OWNER";

    @DubboReference(check = false, parameters = {"serialization=fastjson2ctor"})
    private CustomerProfileVerifyRpcService customerProfileVerify;
    /**
     * 字段：keyId（服务签名 keyId）。
     */
    @Value("${listing.customer-verify.key-id:customer-verify-current}")
    private String keyId = "customer-verify-current";
    /**
     * 字段：secret（服务签名密钥，至少 32 字节）。
     */
    @Value("${listing.customer-verify.signing-secret:}")
    private String secret = "";

    // 仅显式正式HR隔离启动监听器调用同一个实际RPC代理；不是新的业务能力。
    void requireIsolatedTransportReady(){
        ListingCustomerVerifyTransportProbe.requireEcho(customerProfileVerify);
    }

    /**
     * 验证业主档案：当前已验签用户上下文 + 服务身份签名调用 Customer 受权档案验证。
     * 仅 VERIFIED 返回摘要；其余结果与依赖异常均明确失败。
     */
    public VerifiedOwnerProfile verifyOwnerProfile(long customerId) {
        if (customerProfileVerify == null) {
            log.warn("业主档案验证失败：Dubbo 引用未注入");
            throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
        }
        if (!StringUtils.hasText(secret) || secret.getBytes(StandardCharsets.UTF_8).length < 32) {
            log.warn("业主档案验证失败：签名密钥未配置或不足 32 字节");
            throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
        }
        try {
            var verified = VerifiedDomainAuthorization.requireVerifiedContext();
            String operation = verified.context().allowedOperations().contains("customer.read.all")
                    ? "customer.read.all" : "customer.read";
            VerifiedDomainAuthorization.requirePermission(operation);
            String requestId = UUID.randomUUID().toString();
            var request = new RagContextAuthorizedCustomerProfileVerifyRequest(1,
                    new RagCustomerProfileVerifyRequest(1, requestId, customerId, EXPECTED_PROFILE_TYPE),
                    verified.context(), verified.freshness());
            long now = Instant.now().getEpochSecond();
            long expires = Math.min(now + 60, Math.min(verified.context().expiresAtEpochSecond(),
                    Math.min(verified.context().runHardDeadlineEpochSecond(),
                            verified.freshness().notAfterEpochSecond())));
            if (expires <= now) {
                throw new RagException(RagErrorCode.AUTHENTICATION_EXPIRED);
            }
            var unsigned = new RagAuthEnvelope(1, keyId, AUDIENCE, CALLER, RagOperation.READ, requestId,
                    ListingVerifyContractHash.customerProfileVerifyRequestHash(request), RagActorMode.USER,
                    verified.actorId(), now, expires, null, null);
            var envelope = RagRequestSigner.sign(unsigned, secret.getBytes(StandardCharsets.UTF_8));
            CustomerProfileVerifyResponse response;
            try {
                response = customerProfileVerify.verifyOwnerProfileContext(request, envelope);
            } catch (RagException failure) {
                log.warn("业主档案验证失败：RPC 返回 RagException code={}", failure.code());
                throw failure;
            } catch (RuntimeException failure) {
                log.warn("业主档案验证失败：RPC 调用异常", failure);
                throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
            }
            if (response == null || response.requestId() == null || !response.requestId().equals(requestId)) {
                log.warn("业主档案验证失败：响应为空或 requestId 不匹配 response={}", response);
                throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
            }
            if (!CustomerProfileVerifyResponse.VERIFIED.equals(response.result())) {
                throw translate(response.result());
            }
            return new VerifiedOwnerProfile(response.customerId(), response.profileType(),
                    response.brokerId(), response.updatedAtEpochSecond());
        } catch (RagException failure) {
            throw failure;
        } catch (AuthzException failure) {
            log.warn("业主档案验证授权失败：{}", failure.getMessage());
            throw new RagException(switch (failure.code()) {
                case EXPIRED -> RagErrorCode.AUTHENTICATION_EXPIRED;
                case PERMISSION_DENIED -> RagErrorCode.FORBIDDEN;
                default -> RagErrorCode.AUTHENTICATION_FAILED;
            });
        } catch (Exception failure) {
            log.warn("业主档案验证依赖失败：{}", failure.toString(), failure);
            throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
        }
    }

    /** Verify the current submission target; the caller must check the exclusive expiry again before writing. */
    public long verifyForListingSubmission(long listingId, long listingVersion, long ownerCustomerId,
                                           String submissionRequestId) {
        return submissionReceipt(listingId, listingVersion, ownerCustomerId, submissionRequestId).expiresAtEpochSecond();
    }

    public SubmissionOwnerEvidence verifyForListingSubmissionEvidence(long listingId, long listingVersion,
                                                                        long ownerCustomerId, String requestId) {
        var receipt = submissionReceipt(listingId, listingVersion, ownerCustomerId, requestId);
        if (receipt.ownerIdentityRevision() == null) throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
        return new SubmissionOwnerEvidence(receipt.expiresAtEpochSecond(), receipt.ownerIdentityRevision());
    }

    /** 仅核对本单首次提审所读的真实业主；不冒充原直连，也不返回档案明细。 */
    public SubmissionOwnerEvidence verifyStudioSubmissionOwner(
            com.bkanent.common.listing.StudioListingApplication.Command command,
            com.bkanent.common.listing.StudioListingApplication.Delegation delegation,
            long ownerCustomerId, long callerDeadline) {
        var scope = AuthzRequestScope.requireCurrent();
        AuthzRequestScope.requireOperation("listing.status.update.own");
        if (scope != delegation.bound() || customerProfileVerify == null || !StringUtils.hasText(keyId)
                || !StringUtils.hasText(secret) || secret.getBytes(StandardCharsets.UTF_8).length < 32)
            throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
        long issued = Instant.now().getEpochSecond();
        long expiry = Math.min(Math.min(callerDeadline, delegation.deadline()), issued + 30);
        if (expiry <= issued) throw new RagException(RagErrorCode.AUTHENTICATION_EXPIRED);
        var check = new com.bkanent.common.listing.StudioListingApplication.OwnerCheck(
                UUID.randomUUID().toString(), command, ownerCustomerId);
        byte[] key = secret.getBytes(StandardCharsets.UTF_8);
        String actor = scope.context().actorId();
        var envelope = RagRequestSigner.sign(new RagAuthEnvelope(1, keyId, AUDIENCE, CALLER, RagOperation.READ,
                check.requestId(), check.digest(), RagActorMode.USER, actor, issued, expiry, null, null), key);
        try {
            var reply = customerProfileVerify.verifyStudioListingApplicationOwner(check, envelope, delegation);
            if (reply == null || reply.proof() == null || reply.proof().actorMode() != RagActorMode.USER
                    || !actor.equals(reply.proof().actorId()) || reply.proof().issuedAtEpochSecond() < issued
                    || reply.proof().expiresAtEpochSecond() != expiry) throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
            RagRequestSigner.verify(reply.proof(), com.bkanent.common.listing.StudioListingApplication.ownerResponseDigest(
                            check, reply.verified(), reply.ownerIdentityRevision()), CALLER, RagOperation.READ, check.requestId(), null,
                    new RagSigningKey(keyId, AUDIENCE, null, Set.of(RagOperation.READ), key), Instant.now());
            if (!reply.verified() || reply.ownerIdentityRevision() == null) throw new RagException(RagErrorCode.FORBIDDEN);
            return new SubmissionOwnerEvidence(reply.proof().expiresAtEpochSecond(), reply.ownerIdentityRevision());
        } catch (RagException failure) {
            throw failure;
        } catch (RuntimeException unavailable) {
            throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
        }
    }

    private ListingSubmissionOwnerVerifyReceipt submissionReceipt(long listingId, long listingVersion,
                                                                   long ownerCustomerId, String requestId) {
        return verifyForListingCommand(ListingSubmissionOwnerVerifyRequest.SUBMIT_OPERATION,
                (rpcId, evidenceHash) -> new ListingSubmissionOwnerVerifyRequest(ListingSubmissionOwnerVerifyRequest.VERSION,
                        ListingSubmissionOwnerVerifyRequest.PURPOSE, rpcId, requestId, listingId,
                        listingVersion, ownerCustomerId, evidenceHash));
    }

    public record SubmissionOwnerEvidence(long expiresAt, long ownerIdentityRevision) {
        public SubmissionOwnerEvidence {
            if (expiresAt <= 0 || ownerIdentityRevision < 0) throw new IllegalArgumentException("无效的业主身份修订证据");
        }
    }

    public ApprovalOwnerEvidence verifyForListingApprovalOwner(long companyId, long listingId, String applicationId,
            long submittedVersion, String reviewRequestId, long ownerCustomerId, long ownerIdentityRevision) {
        if (customerProfileVerify == null || !StringUtils.hasText(keyId) || !StringUtils.hasText(secret)
                || secret.getBytes(StandardCharsets.UTF_8).length < 32) {
            throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
        }
        try {
            var authorization = AuthzRequestScope.requireCurrent();
            var context = authorization.context();
            AuthzRequestScope.requireOperation(ListingApprovalOwnerCheckRequest.REVIEW_OPERATION);
            if (!CALLER.equals(context.audience()) || context.runId() != null || context.sessionId() != null
                    || context.companyId() == null || context.companyId() != companyId) {
                throw new RagException(RagErrorCode.FORBIDDEN);
            }
            Instant now = Instant.now();
            long start = now.getEpochSecond();
            long deadline = AuthzDeadlines.effectiveDeadline(context, authorization.snapshot(), authorization.freshness());
            long expiry = Math.min(start + ListingApprovalOwnerCheckRequest.MAX_PROOF_SECONDS, deadline - 1);
            if (expiry <= start) throw new RagException(RagErrorCode.AUTHENTICATION_EXPIRED);
            var rpc = new ListingApprovalOwnerCheckRequest(ListingApprovalOwnerCheckRequest.VERSION, UUID.randomUUID().toString(),
                    companyId, listingId, applicationId, submittedVersion, reviewRequestId, ownerCustomerId,
                    ownerIdentityRevision, AuthzCanonicalHash.signedResponseHash(authorization));
            String hash = RagCanonicalHash.requestHash(rpc);
            byte[] signingSecret = secret.getBytes(StandardCharsets.UTF_8);
            var envelope = RagRequestSigner.sign(new RagAuthEnvelope(1, keyId, AUDIENCE, CALLER, RagOperation.READ,
                    rpc.requestId(), hash, RagActorMode.USER, context.actorId(), start, expiry, null, null), signingSecret);
            var receipt = customerProfileVerify.verifyForListingApprovalOwner(rpc, envelope, authorization);
            if (receipt == null || receipt.proof() == null || receipt.proof().expiresAtEpochSecond() != expiry
                    || receipt.proof().issuedAtEpochSecond() < start || receipt.proof().actorMode() != RagActorMode.USER
                    || !context.actorId().equals(receipt.proof().actorId())) {
                throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
            }
            var key = new RagSigningKey(keyId, AUDIENCE, null, Set.of(RagOperation.READ), signingSecret);
            // 比对结果签名绑定同一命令摘要、操作者和期限；未签或过期均不能批准。
            RagRequestSigner.verify(receipt.proof(), RagCanonicalHash.listingApprovalOwnerProofHash(hash, receipt.matches()),
                    CALLER, RagOperation.READ, rpc.requestId(), null, key, Instant.now());
            return new ApprovalOwnerEvidence(receipt.matches(), expiry);
        } catch (RagException failure) {
            throw failure;
        } catch (AuthzException failure) {
            throw new RagException(switch (failure.code()) {
                case EXPIRED -> RagErrorCode.AUTHENTICATION_EXPIRED;
                case PERMISSION_DENIED -> RagErrorCode.FORBIDDEN;
                default -> RagErrorCode.AUTHENTICATION_FAILED;
            });
        } catch (RuntimeException unavailable) {
            throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
        }
    }

    public record ApprovalOwnerEvidence(boolean matches, long expiresAt) { }

    public long verifyForListingOwnerBinding(long listingId, long listingVersion, long ownerCustomerId,
                                             String changeRequestId) {
        return verifyForListingCommand(ListingOwnerBindingVerifyRequest.OPERATION,
                (rpcId, evidenceHash) -> new ListingOwnerBindingVerifyRequest(ListingOwnerBindingVerifyRequest.VERSION,
                        rpcId, changeRequestId, listingId, listingVersion, ownerCustomerId, evidenceHash)).expiresAtEpochSecond();
    }

    /** 登记前只核验命令绑定的业主；返回期限需要在登记写入前再次检查。 */
    public long verifyForListingRegistration(long ownerCustomerId, String registrationCommandId,
                                            String registrationFactsHash) {
        return verifyForListingCommand(ListingRegistrationOwnerVerifyRequest.OPERATION,
                (rpcId, evidenceHash) -> new ListingRegistrationOwnerVerifyRequest(ListingRegistrationOwnerVerifyRequest.VERSION,
                        rpcId, registrationCommandId, registrationFactsHash, ownerCustomerId, evidenceHash)).expiresAtEpochSecond();
    }

    public record FormalOwnerEvidence(String attestationRef,long expiresAt,Long sourceIdentityRevision) {
        public FormalOwnerEvidence {if((attestationRef==null)!=(sourceIdentityRevision==null)||sourceIdentityRevision!=null&&sourceIdentityRevision<0) throw new IllegalArgumentException("Missing source proof version");}
        public FormalOwnerEvidence(String attestationRef,long expiresAt){this(attestationRef,expiresAt,null);}
    }

    /** 仅现有房源登记/明确原房源结构化绑定使用，不变更普通核验或原交易协议。 */
    public FormalOwnerEvidence verifyFormalOwner(String operation,String commandId,String factsHash,
            Long listingId,Long listingVersion,long ownerCustomerId,long company) {
        if(customerProfileVerify==null || !StringUtils.hasText(keyId) || !StringUtils.hasText(secret)
                || secret.getBytes(StandardCharsets.UTF_8).length<32) throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
        try {
            var authorization=AuthzRequestScope.requireCurrent();
            var context=authorization.context();
            if(!CALLER.equals(context.audience()) || context.runId()!=null || context.sessionId()!=null
                    || context.companyId()==null || context.companyId()!=company) throw new RagException(RagErrorCode.FORBIDDEN);
            AuthzRequestScope.requireOperation(operation);
            if(!AuthzRequestScope.hasOperation("customer.read.all")) AuthzRequestScope.requireOperation("customer.read");
            long now=Instant.now().getEpochSecond();
            long expiry=Math.min(now+RagAuthEnvelope.MAX_TTL_SECONDS,
                    AuthzDeadlines.effectiveDeadline(context,authorization.snapshot(),authorization.freshness())-1);
            if(expiry<=now) throw new RagException(RagErrorCode.AUTHENTICATION_EXPIRED);
            var request=new com.bkanent.common.rag.ListingFormalOwnerVerifyRequest(1,UUID.randomUUID().toString(),operation,
                    commandId,factsHash,listingId,listingVersion,ownerCustomerId,company,AuthzCanonicalHash.signedResponseHash(authorization));
            String hash=RagCanonicalHash.requestHash(request);
            byte[] signingSecret=secret.getBytes(StandardCharsets.UTF_8);
            var envelope=RagRequestSigner.sign(new RagAuthEnvelope(1,keyId,AUDIENCE,CALLER,RagOperation.READ,
                    request.requestId(),hash,RagActorMode.USER,context.actorId(),now,expiry,null,null),signingSecret);
            var answer=customerProfileVerify.verifyForListingFormalOwner(request,envelope,authorization);
            if(answer==null || answer.proof()==null || answer.proof().expiresAtEpochSecond()!=expiry
                    || answer.proof().issuedAtEpochSecond()<now || answer.proof().actorMode()!=RagActorMode.USER
                    || !context.actorId().equals(answer.proof().actorId()))
                throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
            RagRequestSigner.verify(answer.proof(),RagCanonicalHash.listingFormalOwnerProofHash(hash,answer.accessible(),answer.attestationRef(),answer.sourceIdentityRevision()),
                    CALLER,RagOperation.READ,request.requestId(),null,new RagSigningKey(keyId,AUDIENCE,null,Set.of(RagOperation.READ),signingSecret),Instant.now());
            if(!answer.accessible()) throw new RagException(RagErrorCode.FORBIDDEN,"ownerProfile");
            return new FormalOwnerEvidence(answer.attestationRef(),expiry,answer.sourceIdentityRevision());
        } catch(RagException failure) {throw failure;}
        catch(AuthzException failure) {throw new RagException(switch(failure.code()){
            case EXPIRED -> RagErrorCode.AUTHENTICATION_EXPIRED;
            case PERMISSION_DENIED -> RagErrorCode.FORBIDDEN;
            default -> RagErrorCode.AUTHENTICATION_FAILED;
        });}
        catch(RuntimeException failure) {throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);}
    }

    private ListingSubmissionOwnerVerifyReceipt verifyForListingCommand(String operation, BiFunction<String, String, Object> selector) {
        if (customerProfileVerify == null || !StringUtils.hasText(keyId) || !StringUtils.hasText(secret)
                || secret.getBytes(StandardCharsets.UTF_8).length < 32) {
            throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
        }
        try {
            var authorization = AuthzRequestScope.requireCurrent();
            var context = authorization.context();
            if (!CALLER.equals(context.audience()) || context.runId() != null || context.sessionId() != null) {
                throw new RagException(RagErrorCode.AUTHENTICATION_FAILED);
            }
            AuthzRequestScope.requireOperation(operation);
            if (!AuthzRequestScope.hasOperation("customer.read.all")) AuthzRequestScope.requireOperation("customer.read");
            long now = Instant.now().getEpochSecond();
            long deadline = AuthzDeadlines.effectiveDeadline(authorization.context(), authorization.snapshot(),
                    authorization.freshness());
            long expires = Math.min(now + RagAuthEnvelope.MAX_TTL_SECONDS, deadline - 1);
            if (expires <= now) throw new RagException(RagErrorCode.AUTHENTICATION_EXPIRED);
            String rpcId = UUID.randomUUID().toString();
            String evidenceHash = AuthzCanonicalHash.signedResponseHash(authorization);
            Object request = selector.apply(rpcId, evidenceHash);
            String hash = RagCanonicalHash.requestHash(request);
            var envelope = RagRequestSigner.sign(new RagAuthEnvelope(1, keyId, AUDIENCE, CALLER, RagOperation.READ,
                    rpcId, hash, RagActorMode.USER, authorization.context().actorId(), now, expires,
                    null, null), secret.getBytes(StandardCharsets.UTF_8));
            var receipt = request instanceof ListingOwnerBindingVerifyRequest ownerBinding
                    ? customerProfileVerify.verifyForListingOwnerBinding(ownerBinding, envelope, authorization)
                    : request instanceof ListingRegistrationOwnerVerifyRequest registration
                        ? customerProfileVerify.verifyForListingRegistration(registration, envelope, authorization)
                        : customerProfileVerify.verifyForListingSubmission((ListingSubmissionOwnerVerifyRequest) request,
                                                                             envelope, authorization);
            if (receipt == null || receipt.contractVersion() != ListingSubmissionOwnerVerifyRequest.VERSION
                    || !rpcId.equals(receipt.requestId()) || !hash.equals(receipt.requestHash())) {
                throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
            }
            if (receipt.result() == ListingSubmissionOwnerVerifyReceipt.Result.UNAVAILABLE) {
                throw new RagException(RagErrorCode.FORBIDDEN, "ownerProfile");
            }
            if (receipt.result() != ListingSubmissionOwnerVerifyReceipt.Result.VERIFIED
                    || receipt.expiresAtEpochSecond() != expires) {
                throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
            }
            if (Instant.now().getEpochSecond() >= expires) throw new RagException(RagErrorCode.AUTHENTICATION_EXPIRED);
            return receipt;
        } catch (RagException failure) {
            throw failure;
        } catch (AuthzException failure) {
            throw new RagException(switch (failure.code()) {
                case EXPIRED -> RagErrorCode.AUTHENTICATION_EXPIRED;
                case PERMISSION_DENIED -> RagErrorCode.FORBIDDEN;
                default -> RagErrorCode.AUTHENTICATION_FAILED;
            });
        } catch (RuntimeException failure) {
            throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
        }
    }

    /**
     * 非 VERIFIED 结果映射为明确的失败关闭错误，不区分档案缺失与无权的内部细节。
     */
    private static RagException translate(String result) {
        if (CustomerProfileVerifyResponse.NOT_FOUND.equals(result)) {
            return new RagException(RagErrorCode.NOT_FOUND, "ownerProfile");
        }
        if (CustomerProfileVerifyResponse.NOT_ACCESSIBLE.equals(result)) {
            return new RagException(RagErrorCode.FORBIDDEN, "ownerProfile");
        }
        if (CustomerProfileVerifyResponse.INVALID_PROFILE_TYPE.equals(result)) {
            return new RagException(RagErrorCode.INVALID_ARGUMENT, "ownerProfile");
        }
        return new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE, "ownerProfile");
    }

    /**
     * 已验证业主档案摘要（id、类型、经纪人、更新时间）。
     */
    public record VerifiedOwnerProfile(Long customerId, String profileType, Long brokerId,
                                       Long updatedAtEpochSecond) {
    }
}
