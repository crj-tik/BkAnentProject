package com.bkanent.listing.rpc;

import com.bkanent.common.authz.AuthzResponse;
import com.bkanent.common.listing.ListingBusinessResponse;
import com.bkanent.common.listing.ListingMarketingCandidatePage;
import com.bkanent.common.listing.ListingSnapshotBatchReadItem;
import com.bkanent.common.listing.ListingSnapshotCheckItem;
import com.bkanent.common.listing.ListingSourceSnapshot;
import com.bkanent.common.rag.RagAuthEnvelope;
import com.bkanent.common.rag.RagException;
import com.bkanent.common.rag.RagErrorCode;
import com.bkanent.common.rag.RagContextAuthorizedMarketingCandidatesRequest;
import com.bkanent.common.rag.RagAuthorizedListingBusinessBatchReadRequest;
import com.bkanent.common.rag.RagAuthorizedListingBusinessCheckRequest;
import com.bkanent.common.rag.RagAuthorizedListingBusinessSearchRequest;
import com.bkanent.common.rpc.ListingBusinessSourceRpcService;
import com.bkanent.listing.config.ListingAuthorizationProperties;
import com.bkanent.listing.source.ListingBusinessSourceService;
import org.apache.dubbo.config.annotation.DubboService;

import java.util.function.Supplier;

/** Internal stable-source transport; every method opens the same verified user scope as the HTTP ingress. */
@DubboService(serialization = "fastjson2ctor", preferSerialization = "fastjson2ctor")
public class ListingBusinessSourceRpcServiceImpl implements ListingBusinessSourceRpcService {
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private StudioTradeCurrentRead tradeCurrent;
    @Override
    public com.bkanent.common.listing.StudioTradeCurrentRef.Reply readStudioTradeCurrent(
            com.bkanent.common.listing.StudioTradeCurrentRef.Request request,RagAuthEnvelope caller,AuthzResponse auth){
        if(tradeCurrent==null)throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
        return tradeCurrent.read(request,caller,auth);
    }

    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private StudioViewingAppointmentRead viewingAppointment;
    @Override
    public com.bkanent.common.viewing.StudioViewingAppointment.Reply readStudioViewingAppointment(
            com.bkanent.common.viewing.StudioViewingAppointment.Request request,RagAuthEnvelope caller,AuthzResponse auth){
        if(viewingAppointment==null)throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
        return viewingAppointment.read(request,caller,auth);
    }

    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private StudioManagedListingRead managedListingRead;
    @Override
    public com.bkanent.common.listing.StudioManagedListingRef.Reply readStudioManagedListing(
            com.bkanent.common.listing.StudioManagedListingRef.Request request, RagAuthEnvelope caller, AuthzResponse auth){
        if(managedListingRead==null)throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
        return managedListingRead.read(request,caller,auth);
    }

    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private com.bkanent.listing.service.StudioListingApplicationSubmit applicationSubmit;

    @Override
    public com.bkanent.common.listing.StudioListingApplicationReceipt.Reply readStudioListingApplicationReceipt(
            com.bkanent.common.listing.StudioListingApplicationReceipt.Request request, RagAuthEnvelope caller, AuthzResponse auth) {
        if (applicationSubmit == null) throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
        return applicationSubmit.readReceipt(request, caller, auth);
    }

    @Override
    public com.bkanent.common.listing.StudioListingApplication.Reply submitStudioListingApplication(
            com.bkanent.common.listing.StudioListingApplication.Command command, RagAuthEnvelope caller,
            com.bkanent.common.listing.StudioListingApplication.Delegation delegation) {
        if (applicationSubmit == null) throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
        try {
            return applicationSubmit.submit(command, caller, delegation);
        } catch (com.bkanent.listing.service.ListingDelistConflict.Failure conflict) {
            // 新 RPC 只外送稳定原因，不序列化原域异常、查询内容或客户事实。
            throw switch (conflict.getMessage()) {
                case "LISTING_VERSION_CONFLICT" -> new RagException(RagErrorCode.SOURCE_VERSION_CONFLICT, "expectedVersion");
                case "REQUEST_ID_CONFLICT" -> new RagException(RagErrorCode.SOURCE_VERSION_CONFLICT, "requestId");
                case "LISTING_APPLICATION_PENDING" -> new RagException(RagErrorCode.SOURCE_VERSION_CONFLICT, "pendingApplication");
                case "PHYSICAL_IDENTITY_REQUIRED", "FORMAL_OWNER_REQUIRED", "HISTORY_INSUFFICIENT", "DELIST_CYCLE_CONFLICT" ->
                        new RagException(RagErrorCode.INVALID_ARGUMENT, "firstSubmissionPrerequisite");
                case "OWNER_VERIFICATION_EXPIRED" -> new RagException(RagErrorCode.AUTHENTICATION_EXPIRED);
                default -> new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
            };
        } catch (com.bkanent.listing.service.ListingApplicationConflict rejected) {
            throw switch (rejected.getMessage()) {
                case "LISTING_APPLICATION_PENDING" -> new RagException(RagErrorCode.SOURCE_VERSION_CONFLICT, "pendingApplication");
                case "STUDIO_FIRST_APPLICATION_REQUIRED", "CURRENT_FACTS_INVALID", "DELIST_CYCLE_CONFLICT",
                        "HISTORY_INSUFFICIENT", "NOT_APPLICABLE", "FIRST_APPLICATION_REQUIRED", "OWNER_ADJUSTMENT_REQUIRED" ->
                        new RagException(RagErrorCode.INVALID_ARGUMENT, "firstSubmissionPrerequisite");
                case "OWNER_VERIFICATION_EXPIRED" -> new RagException(RagErrorCode.AUTHENTICATION_EXPIRED);
                default -> new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
            };
        }
    }

    private final com.bkanent.listing.rag.ListingRagIdentity identity;
    private final ListingAuthorizationProperties authorizationProperties;
    private final ListingBusinessSourceService source;
    private final com.bkanent.listing.source.ListingMarketingCandidateService candidates;
    private final com.fasterxml.jackson.databind.ObjectReader candidateInput;

    public ListingBusinessSourceRpcServiceImpl(com.bkanent.listing.rag.ListingRagIdentity identity,
                                               ListingAuthorizationProperties authorizationProperties,
                                               ListingBusinessSourceService source,
                                               com.bkanent.listing.source.ListingMarketingCandidateService candidates,
                                               com.fasterxml.jackson.databind.ObjectMapper mapper) {
        this.identity = identity;
        this.authorizationProperties = authorizationProperties;
        this.source = source;
        this.candidates = candidates;
        this.candidateInput = mapper.readerFor(com.fasterxml.jackson.databind.JsonNode.class)
                .with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY,
                        com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    }

    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private com.bkanent.listing.source.ListingBuyerMatchSource buyerMatchSource;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private com.bkanent.listing.service.ListingOwnerTradeInterviewSource ownerTradeInterview;
    @Override
    public com.bkanent.common.interview.OwnerTradeInterview.TradeReply ownerTradeInterview(
            com.bkanent.common.interview.OwnerTradeInterview.TradeRequest request,RagAuthEnvelope authentication,AuthzResponse authorization){
        return readOwnerTrade(request,authentication,authorization,null);
    }
    @Override
    public com.bkanent.common.interview.OwnerTradeInterview.TradeReply studioOwnerTradeSource(
            com.bkanent.common.interview.OwnerTradeInterview.TradeRequest request,RagAuthEnvelope authentication,AuthzResponse authorization,com.bkanent.common.interview.StudioOwnerTrade.Access access){
        if(access==null)throw new RagException(RagErrorCode.FORBIDDEN);
        return readOwnerTrade(request,authentication,authorization,access);
    }
    private com.bkanent.common.interview.OwnerTradeInterview.TradeReply readOwnerTrade(
            com.bkanent.common.interview.OwnerTradeInterview.TradeRequest request,RagAuthEnvelope authentication,AuthzResponse authorization,com.bkanent.common.interview.StudioOwnerTrade.Access access){
        if(!authorizationProperties.isEnabled())throw new RagException(RagErrorCode.AUTHENTICATION_FAILED);
        if(ownerTradeInterview==null)throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
        try(var verified=identity.openStudioOwnerTrade(request,authentication,authorization,authorizationProperties.decodedAuthorityPublicKeys(),access)){
            var facts=ownerTradeInterview.read(request);
            if(access!=null)access.target().check(facts);
            return new com.bkanent.common.interview.OwnerTradeInterview.TradeReply(facts,identity.signOwnerTradeInterview(authentication,facts));
        }catch(com.bkanent.common.authz.AuthzException e){
            if(access!=null&&e.code()==com.bkanent.common.authz.AuthzErrorCode.CONTEXT_CONFLICT)throw new RagException(RagErrorCode.SOURCE_VERSION_CONFLICT);
            throw new RagException(e.code()==com.bkanent.common.authz.AuthzErrorCode.PERMISSION_DENIED?RagErrorCode.FORBIDDEN:RagErrorCode.AUTHENTICATION_FAILED);
        }
    }


    @Override
    public com.bkanent.common.listing.ListingBuyerMatchRead.Reply buyerMatchRead(
            com.bkanent.common.rag.RagContextAuthorizedBuyerMatchReadRequest request,RagAuthEnvelope authentication){
        if(!authorizationProperties.isEnabled())throw new RagException(RagErrorCode.AUTHENTICATION_FAILED);
        if(buyerMatchSource==null)throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
        var reply=buyerMatchSource.read(request,()->identity.verifyBuyerMatchReadContext(request,authentication,
                authorizationProperties.decodedAuthorityPublicKeys()));
        return identity.signBuyerMatchReply(reply,authentication);
    }

    @Override
    public com.bkanent.common.listing.ListingBuyerMatchRead.Reply buyerMatchRecordCheck(
            com.bkanent.common.rag.RagAuthorizedBuyerMatchRecordCheck request,RagAuthEnvelope authentication,AuthzResponse authorization){
        if(!authorizationProperties.isEnabled()||request==null||authentication==null||authorization==null
                ||!"customer-service".equals(authentication.callerService()))throw new RagException(RagErrorCode.AUTHENTICATION_FAILED);
        if(buyerMatchSource==null)throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
        try(var ignored=identity.openAuthorizedBusinessSourceScope(request,request.requestId(),request.authorizationEvidenceHash(),
                authentication,authorization,authorizationProperties.decodedAuthorityPublicKeys())){
            var ctx=authorization.context();
            if(ctx.companyId()==null||ctx.companyId()<=0||authentication.expiresAtEpochSecond()>ctx.expiresAtEpochSecond()
                    ||authentication.expiresAtEpochSecond()>ctx.runHardDeadlineEpochSecond()
                    ||authentication.expiresAtEpochSecond()>authorization.freshness().notAfterEpochSecond())
                throw new RagException(RagErrorCode.AUTHENTICATION_FAILED);
            if(!com.bkanent.common.authz.AuthzRequestScope.hasOperation(request.matchOperation()))
                throw new RagException(RagErrorCode.FORBIDDEN);
            var reply=buyerMatchSource.recordCheck(request.requestId(),request.query(),ctx.companyId(),()->{
                com.bkanent.common.authz.AuthzRequestScope.requireOperation(request.matchOperation());
                return identity.requireReader(null);
            },request.history());
            return identity.signBuyerMatchReply(reply,authentication);
        }
    }

    @Override
    public ListingBusinessResponse<ListingSourceSnapshot> search(
            RagAuthorizedListingBusinessSearchRequest request, RagAuthEnvelope authentication,
            AuthzResponse authorization) {
        return authorized(request, request == null ? null : request.requestId(),
                request == null ? null : request.authorizationEvidenceHash(), authentication, authorization,
                () -> source.search(request.request()));
    }

    @Override
    public ListingBusinessResponse<ListingSnapshotBatchReadItem> batchRead(
            RagAuthorizedListingBusinessBatchReadRequest request, RagAuthEnvelope authentication,
            AuthzResponse authorization) {
        return authorized(request, request == null ? null : request.requestId(),
                request == null ? null : request.authorizationEvidenceHash(), authentication, authorization,
                () -> source.batchRead(request.request()));
    }

    @Override
    public ListingBusinessResponse<ListingSnapshotBatchReadItem> batchReadContext(
            com.bkanent.common.rag.RagContextAuthorizedListingBusinessBatchReadRequest request,
            RagAuthEnvelope authentication) {
        if (request == null) throw com.bkanent.listing.source.ListingBusinessApiException.invalidArgument();
        return source.batchRead(request.request(), () -> identity.verifyAuthorizedBusinessSourceContext(
                request, authentication, authorizationProperties.decodedAuthorityPublicKeys()));
    }

    @Override
    public ListingMarketingCandidatePage marketingCandidates(RagContextAuthorizedMarketingCandidatesRequest request,
                                                               RagAuthEnvelope authentication) {
        if (request == null) throw new RagException(RagErrorCode.INVALID_ARGUMENT);
        var authority = authorizationProperties.decodedAuthorityPublicKeys();
        identity.verifyMarketingCandidateContext(request, authentication, authority);
        try {
            var query = candidateInput.readTree(request.queryJson());
            if (query != null && query.has("ownListingRef")) {
                // 精确续作只能从本人草稿发起，不接受仅有全量房源读权的主体。
                var operations = request.authorizationContext().allowedOperations();
                if (!operations.contains("listing.read") || !operations.contains("marketing.draft.write.own")) {
                    throw new RagException(RagErrorCode.FORBIDDEN);
                }
            }
            return candidates.search(query, () -> identity.verifyMarketingCandidateContext(request, authentication, authority));
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
            throw new RagException(RagErrorCode.INVALID_ARGUMENT);
        } catch (com.bkanent.listing.source.ListingBusinessApiException rejected) {
            throw new RagException(switch (rejected.status().value()) {
                case 400 -> RagErrorCode.INVALID_ARGUMENT;
                case 401 -> RagErrorCode.AUTHENTICATION_FAILED;
                case 403 -> RagErrorCode.FORBIDDEN;
                default -> RagErrorCode.DEPENDENCY_UNAVAILABLE;
            });
        }
    }

    @Override
    public ListingMarketingCandidatePage.Item checkMarketingCandidate(
            com.bkanent.common.rag.RagContextAuthorizedMarketingCandidateCheckRequest request,
            RagAuthEnvelope authentication) {
        if (request == null) throw new RagException(RagErrorCode.INVALID_ARGUMENT);
        var authority = authorizationProperties.decodedAuthorityPublicKeys();
        try {
            return candidates.check(request.input(),
                    () -> identity.verifyMarketingCandidateCheckContext(request, authentication, authority));
        } catch (com.bkanent.listing.source.ListingBusinessApiException rejected) {
            throw new RagException(switch (rejected.status().value()) {
                case 400 -> RagErrorCode.INVALID_ARGUMENT;
                case 401 -> RagErrorCode.AUTHENTICATION_FAILED;
                case 403 -> RagErrorCode.FORBIDDEN;
                case 409 -> RagErrorCode.SOURCE_VERSION_CONFLICT;
                default -> RagErrorCode.DEPENDENCY_UNAVAILABLE;
            });
        }
    }

    @Override
    public com.bkanent.common.listing.ListingMarketingCaseAlternatives marketingCaseAlternatives(
            com.bkanent.common.rag.RagContextAuthorizedMarketingCaseAlternativesRequest request, RagAuthEnvelope authentication) {
        if (request == null) throw new RagException(RagErrorCode.INVALID_ARGUMENT);
        var authority = authorizationProperties.decodedAuthorityPublicKeys();
        try {
            var items = source.findCaseAlternatives(request.input(),
                    () -> identity.verifyMarketingCaseAlternativesContext(request, authentication, authority));
            if (items == null) throw com.bkanent.listing.source.ListingBusinessApiException.notAccessible();
            return new com.bkanent.common.listing.ListingMarketingCaseAlternatives(items);
        } catch (com.bkanent.listing.source.ListingBusinessApiException rejected) {
            throw new RagException(switch (rejected.status().value()) {
                case 400 -> RagErrorCode.INVALID_ARGUMENT;
                case 401 -> RagErrorCode.AUTHENTICATION_FAILED;
                case 403 -> RagErrorCode.FORBIDDEN;
                case 409 -> RagErrorCode.SOURCE_VERSION_CONFLICT;
                default -> RagErrorCode.DEPENDENCY_UNAVAILABLE;
            });
        }
    }

    @org.springframework.beans.factory.annotation.Autowired
    private com.bkanent.listing.service.ListingTradeCaseStatus tradeStatus;

    @Override
    public com.bkanent.common.rag.ListingTradeCaseStatusCheck.Status tradeCaseStatus(
            com.bkanent.common.rag.ListingTradeCaseStatusCheck request,RagAuthEnvelope authentication) {
        identity.verifyTradeCaseStatus(request,authentication);
        if(tradeStatus==null)throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
        return tradeStatus.exact(request);
    }

    @Override
    public boolean checkAcceptedPublication(com.bkanent.common.rag.ListingAcceptedPublicationCheck request,
            RagAuthEnvelope authentication,AuthzResponse authorization,com.bkanent.common.authz.RequestBinding ingress) {
        try(var ignored=identity.openAcceptedPublicationSource(request,authentication,authorization,ingress,
                authorizationProperties.decodedAuthorityPublicKeys())){
            boolean matched=source.matchesAcceptedPublication(request.applicant(),request.listing(),
                    request.listingVersion(),request.sourceHash());
            com.bkanent.common.authz.AuthzRequestScope.requireOperation(com.bkanent.common.rag.ListingAcceptedPublicationCheck.OPERATION);
            return matched;
        }
    }

    @Override
    public ListingBusinessResponse<ListingSnapshotCheckItem> check(
            RagAuthorizedListingBusinessCheckRequest request, RagAuthEnvelope authentication,
            AuthzResponse authorization) {
        return authorized(request, request == null ? null : request.requestId(),
                request == null ? null : request.authorizationEvidenceHash(), authentication, authorization,
                () -> source.check(request.request()));
    }

    @Override public boolean recommendationVersionsCurrent(com.bkanent.common.rag.RagAuthorizedListingRecommendationCheckRequest request,
             RagAuthEnvelope authentication,AuthzResponse authorization){
        if(request==null||authentication==null||!"agent-service".equals(authentication.callerService())
                ||!authorizationProperties.isEnabled())throw new RagException(RagErrorCode.AUTHENTICATION_FAILED);
        if(buyerMatchSource==null)throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
        return authorized(request,request.requestId(),request.authorizationEvidenceHash(),authentication,authorization,
                ()->buyerMatchSource.recommendationVersionsCurrent(request.request(),()->identity.requireReader(null)));
    }

    private <T> T authorized(Object request, String requestId, String authorizationEvidenceHash,
                             RagAuthEnvelope authentication, AuthzResponse authorization,
                             Supplier<T> action) {
        try (var ignored = identity.openAuthorizedBusinessSourceScope(request, requestId,
                authorizationEvidenceHash, authentication, authorization,
                authorizationProperties.decodedAuthorityPublicKeys())) {
            return action.get();
        }
    }
}
