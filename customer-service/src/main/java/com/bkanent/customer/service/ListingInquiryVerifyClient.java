package com.bkanent.customer.service;

import com.bkanent.common.a2a.VerifiedDomainAuthorization;
import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzDeadlines;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.rag.ListingDirectInquiryVerifyRequest;
import com.bkanent.common.rag.ListingOwnerEntrustCheck;
import com.bkanent.common.rag.RagCanonicalHash;
import com.bkanent.common.rag.RagActorMode;
import com.bkanent.common.rag.RagAuthEnvelope;
import com.bkanent.common.rag.RagContextAuthorizedListingInquiryVerifyRequest;
import com.bkanent.common.rag.RagErrorCode;
import com.bkanent.common.rag.RagException;
import com.bkanent.common.rag.RagListingInquiryVerifyRequest;
import com.bkanent.common.rag.RagOperation;
import com.bkanent.common.rag.RagRequestSigner;
import com.bkanent.common.rpc.ListingInquiryVerifyResponse;
import com.bkanent.common.rpc.ListingInquiryVerifyRpcService;
import com.bkanent.customer.rpc.CustomerVerifyContractHash;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;

/**
 * Customer→Listing 咨询房源验证签名 RPC 调用方，参照营销侧 CampaignListingSnapshotClient：
 * 复用当前已验证的用户授权上下文，转发签名上下文并对请求做服务级 HMAC 签名；
 * 密钥未配置、依赖不可用或响应异常时失败关闭（DEPENDENCY_UNAVAILABLE 语义），
 * 不以请求字段推断身份。
 */
@Component
public class ListingInquiryVerifyClient {

    /**
     * 目标服务受众。
     */
    public static final String LISTING_SERVICE = "listing-master-service";

    /**
     * 本服务调用方名称。
     */
    public static final String CALLER_SERVICE = "customer-service";

    @DubboReference(check = false, parameters = {"serialization=fastjson2ctor"})
    private ListingInquiryVerifyRpcService listings;

    private final String keyId;
    private final String secret;

    public ListingInquiryVerifyClient(
            @Value("${customer.listing-inquiry-verify.key-id:customer-inquiry-verify-current}") String keyId,
            @Value("${customer.listing-inquiry-verify.signing-secret:}") String secret) {
        this.keyId = keyId;
        this.secret = secret;
    }

    /**
     * 验证咨询目标房源当前可咨询（在售且当前操作人具备 listing.read 范围）。
     * 返回 ACCESSIBLE/NOT_ACCESSIBLE 业务结果；验签或依赖失败抛出异常。
     */
    public ListingInquiryVerifyResponse verify(Long listingId) {
        if (listingId == null || listingId <= 0) {
            throw new RagException(RagErrorCode.INVALID_ARGUMENT, "listingId");
        }
        if (listings == null) {
            throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
        }
        if (secret == null || secret.isBlank() || secret.getBytes(StandardCharsets.UTF_8).length < 32) {
            throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
        }
        VerifiedDomainAuthorization.VerifiedContext verified = VerifiedDomainAuthorization.requireVerifiedContext();
        String operation = verified.context().allowedOperations().contains("listing.read.all")
                ? "listing.read.all" : "listing.read";
        VerifiedDomainAuthorization.requirePermission(operation);
        if (verified.context().runId() == null && verified.context().sessionId() == null) {
            return verifyDirect(listingId);
        }
        String requestId = UUID.randomUUID().toString();
        RagContextAuthorizedListingInquiryVerifyRequest request = new RagContextAuthorizedListingInquiryVerifyRequest(
                1, new RagListingInquiryVerifyRequest(1, requestId, listingId),
                verified.context(), verified.freshness());
        long now = Instant.now().getEpochSecond();
        long expires = Math.min(now + 60, Math.min(verified.context().expiresAtEpochSecond(),
                Math.min(verified.context().runHardDeadlineEpochSecond(),
                        verified.freshness().notAfterEpochSecond())));
        if (expires <= now) {
            throw new RagException(RagErrorCode.AUTHENTICATION_EXPIRED);
        }
        RagAuthEnvelope unsigned = new RagAuthEnvelope(1, keyId, LISTING_SERVICE, CALLER_SERVICE,
                RagOperation.READ, requestId, CustomerVerifyContractHash.listingInquiryVerifyRequestHash(request),
                RagActorMode.USER, verified.actorId(), now, expires, null, null);
        RagAuthEnvelope envelope = RagRequestSigner.sign(unsigned, secret.getBytes(StandardCharsets.UTF_8));
        ListingInquiryVerifyResponse response;
        try {
            response = listings.verifyInquiryListingContext(request, envelope);
        } catch (RagException failure) {
            throw failure;
        } catch (RuntimeException failure) {
            throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
        }
        if (response == null || !requestId.equals(response.requestId())
                || (ListingInquiryVerifyResponse.ACCESSIBLE.equals(response.result())&&!listingId.equals(response.listingId()))) {
            throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
        }
        requireProjectProof(response,envelope);
        return response;
    }
    public void requireOwnerEntrust(long customerId, long ownerUserId, long entrustId, long listingId) {
        var auth = AuthzRequestScope.requireCurrent();
        var origin = AuthzRequestScope.requireOriginalIngress();
        AuthzRequestScope.requireOperation(AuthzRequestScope.hasOperation(ListingOwnerEntrustCheck.ALL)
                ? ListingOwnerEntrustCheck.ALL : ListingOwnerEntrustCheck.OWN);
        if (listings == null || secret == null || secret.getBytes(StandardCharsets.UTF_8).length < 32 || secret.isBlank())
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        long now = Instant.now().getEpochSecond();
        long expires = Math.min(now + 15,
                AuthzDeadlines.effectiveDeadline(auth.context(), auth.snapshot(), auth.freshness()) - 1);
        if (expires <= now) throw new AuthzException(AuthzErrorCode.EXPIRED);
        var check = new ListingOwnerEntrustCheck(ListingOwnerEntrustCheck.VERSION, UUID.randomUUID().toString(),
                customerId, ownerUserId, entrustId, listingId, AuthzCanonicalHash.signedResponseHash(auth),
                AuthzCanonicalHash.requestBindingHash(origin.binding()), origin.credentialDigest());
        var envelope = RagRequestSigner.sign(new RagAuthEnvelope(1, keyId, LISTING_SERVICE, CALLER_SERVICE,
                RagOperation.READ, check.requestId(), RagCanonicalHash.requestHash(check), RagActorMode.USER,
                auth.context().actorId(), now, expires, null, null), secret.getBytes(StandardCharsets.UTF_8));
        try {
            if (!listings.checkOwnerEntrust(check, envelope, auth, origin.binding()))
                throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        } catch (RagException failure) {
            throw new AuthzException(switch (failure.code()) {
                case FORBIDDEN -> AuthzErrorCode.PERMISSION_DENIED;
                case AUTHENTICATION_EXPIRED -> AuthzErrorCode.EXPIRED;
                default -> AuthzErrorCode.AUTHORIZATION_UNAVAILABLE;
            });
        } catch (AuthzException failure) {
            throw failure;
        } catch (RuntimeException unavailable) {
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
    }

    public com.bkanent.common.rpc.ListingOwnerContactReadReply readOwnerContact(long listingId,java.util.List<Long> sources,boolean correction) {
        var auth=AuthzRequestScope.requireCurrent(); var origin=AuthzRequestScope.requireOriginalIngress();
        if(listings==null||secret==null||secret.isBlank()||secret.getBytes(StandardCharsets.UTF_8).length<32)
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        long now=Instant.now().getEpochSecond(),expires=Math.min(now+15,
                AuthzDeadlines.effectiveDeadline(auth.context(),auth.snapshot(),auth.freshness())-1);
        if(expires<=now)throw new AuthzException(AuthzErrorCode.EXPIRED);
        var input=new com.bkanent.common.rag.ListingOwnerContactReadRequest(1,UUID.randomUUID().toString(),listingId,sources,correction,
                AuthzCanonicalHash.signedResponseHash(auth),AuthzCanonicalHash.requestBindingHash(origin.binding()),origin.credentialDigest());
        var envelope=RagRequestSigner.sign(new RagAuthEnvelope(1,keyId,LISTING_SERVICE,CALLER_SERVICE,RagOperation.READ,
                input.requestId(),RagCanonicalHash.requestHash(input),RagActorMode.USER,auth.context().actorId(),
                now,expires,null,null),secret.getBytes(StandardCharsets.UTF_8));
        try {
            var result=listings.readOwnerContactBinding(input,envelope,auth,origin.binding());
            if(result==null||result.proof()==null||result.listingId()!=listingId||result.sourceId()<=0||result.version()<0
                    ||result.currentActor()<=0||result.currentBroker()<=0||!input.requestId().equals(result.requestId())
                    ||!Long.valueOf(result.companyId()).equals(auth.context().companyId())||
                    result.proof().actorMode()!=RagActorMode.USER||!auth.context().actorId().equals(result.proof().actorId())
                    ||result.proof().issuedAtEpochSecond()<now||result.proof().expiresAtEpochSecond()!=expires)
                throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
            RagRequestSigner.verify(result.proof(),RagCanonicalHash.listingOwnerContactProofHash(envelope.requestHash(),result),
                    CALLER_SERVICE,RagOperation.READ,envelope.requestId(),null,
                    new com.bkanent.common.rag.RagSigningKey(keyId,LISTING_SERVICE,null,java.util.Set.of(RagOperation.READ),secret.getBytes(StandardCharsets.UTF_8)),Instant.now());
            return result;
        }catch(RagException failure){
            throw new AuthzException(switch(failure.code()){
                case FORBIDDEN,NOT_FOUND->AuthzErrorCode.PERMISSION_DENIED;
                case AUTHENTICATION_EXPIRED->AuthzErrorCode.EXPIRED;
                default->AuthzErrorCode.AUTHORIZATION_UNAVAILABLE;
            });
        }catch(AuthzException failure){throw failure;}
        catch(RuntimeException failure){throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);}
    }

    private void requireProjectProof(ListingInquiryVerifyResponse response,RagAuthEnvelope original) {
        if(response.project()==null) {
            if(response.projectProof()!=null) throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
            return; // 原早期房源可继续已有业务，但不形成可核项目事实。
        }
        var proof=response.projectProof();
        if(proof==null||proof.actorMode()!=RagActorMode.USER||!original.actorId().equals(proof.actorId())
                ||proof.issuedAtEpochSecond()<original.issuedAtEpochSecond()
                ||proof.expiresAtEpochSecond()!=original.expiresAtEpochSecond())
            throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
        RagRequestSigner.verify(proof,response.project().proofHash(original.requestHash(),response.listingId(),response.listingVersion()),
                CALLER_SERVICE,RagOperation.READ,original.requestId(),null,
                new com.bkanent.common.rag.RagSigningKey(keyId,LISTING_SERVICE,null,java.util.Set.of(RagOperation.READ),
                        secret.getBytes(StandardCharsets.UTF_8)),Instant.now());
    }

    private ListingInquiryVerifyResponse verifyDirect(long listingId) {
        var auth = AuthzRequestScope.requireCurrent();
        var context = auth.context();
        if (!CALLER_SERVICE.equals(context.audience()) || context.runId() != null || context.sessionId() != null) {
            throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        }
        AuthzRequestScope.requireOperation(AuthzRequestScope.hasOperation("customer.inquiry.write.all")
                ? "customer.inquiry.write.all" : "customer.inquiry.write.own");
        AuthzRequestScope.requireOperation(AuthzRequestScope.hasOperation("listing.read.all") ? "listing.read.all" : "listing.read");
        // 普通 HTTP 只转发实际入口凭据及精确房源；保留旧 Agent 运行合约原样。
        var input = new ListingDirectInquiryVerifyRequest(ListingDirectInquiryVerifyRequest.VERSION,
                UUID.randomUUID().toString(), listingId, AuthzCanonicalHash.signedResponseHash(auth));
        long now = Instant.now().getEpochSecond();
        long expires = Math.min(now + 15, AuthzDeadlines.effectiveDeadline(context, auth.snapshot(), auth.freshness()) - 1);
        if (expires <= now) throw new AuthzException(AuthzErrorCode.EXPIRED);
        var envelope = RagRequestSigner.sign(new RagAuthEnvelope(1, keyId, LISTING_SERVICE, CALLER_SERVICE,
                RagOperation.READ, input.requestId(), RagCanonicalHash.requestHash(input), RagActorMode.USER,
                context.actorId(), now, expires, null, null), secret.getBytes(StandardCharsets.UTF_8));
        try {
            var response = listings.verifyDirectInquiry(input, envelope, auth);
            if (response == null || !input.requestId().equals(response.requestId())
                    || (ListingInquiryVerifyResponse.ACCESSIBLE.equals(response.result())
                        && !Long.valueOf(listingId).equals(response.listingId()))) {
                throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
            }
            requireProjectProof(response,envelope);
            return response;
        } catch (RagException failure) {
            throw new AuthzException(switch (failure.code()) {
                case FORBIDDEN -> AuthzErrorCode.PERMISSION_DENIED;
                case AUTHENTICATION_EXPIRED -> AuthzErrorCode.EXPIRED;
                default -> AuthzErrorCode.AUTHORIZATION_UNAVAILABLE;
            });
        } catch (AuthzException failure) {
            throw failure;
        } catch (RuntimeException unavailable) {
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
    }

}
