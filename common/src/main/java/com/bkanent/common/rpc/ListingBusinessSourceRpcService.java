package com.bkanent.common.rpc;

import com.bkanent.common.authz.AuthzResponse;
import com.bkanent.common.listing.ListingBusinessResponse;
import com.bkanent.common.listing.ListingMarketingCandidatePage;
import com.bkanent.common.listing.ListingSnapshotBatchReadItem;
import com.bkanent.common.listing.ListingSnapshotCheckItem;
import com.bkanent.common.listing.ListingSourceSnapshot;
import com.bkanent.common.rag.RagAuthEnvelope;
import com.bkanent.common.rag.RagAuthorizedListingBusinessBatchReadRequest;
import com.bkanent.common.rag.RagAuthorizedListingBusinessCheckRequest;
import com.bkanent.common.rag.RagAuthorizedListingBusinessSearchRequest;
import com.bkanent.common.rag.RagContextAuthorizedListingBusinessBatchReadRequest;
import com.bkanent.common.rag.RagContextAuthorizedMarketingCandidatesRequest;
import com.bkanent.common.rag.RagContextAuthorizedMarketingCandidateCheckRequest;

/** User-authorized internal transport for the stable Listing source API. */
public interface ListingBusinessSourceRpcService {
    /** 签约/过户精确当前态。无写/历史回退；旧制品明确不可用。 */
    default com.bkanent.common.listing.StudioTradeCurrentRef.Reply readStudioTradeCurrent(
            com.bkanent.common.listing.StudioTradeCurrentRef.Request request,RagAuthEnvelope caller,AuthzResponse auth){
        throw new com.bkanent.common.rag.RagException(com.bkanent.common.rag.RagErrorCode.DEPENDENCY_UNAVAILABLE);
    }

    /** 精确重读当前用户该工作的原受理事实；不转发业主明细。 */
    default com.bkanent.common.listing.StudioListingApplicationReceipt.Reply readStudioListingApplicationReceipt(
            com.bkanent.common.listing.StudioListingApplicationReceipt.Request request, RagAuthEnvelope caller, AuthzResponse auth) {
        throw new com.bkanent.common.rag.RagException(com.bkanent.common.rag.RagErrorCode.DEPENDENCY_UNAVAILABLE);
    }

    /** 只接受一次首上架送审委托；没有实现时不转发到通用写接口。 */
    default com.bkanent.common.listing.StudioListingApplication.Reply submitStudioListingApplication(
            com.bkanent.common.listing.StudioListingApplication.Command command, RagAuthEnvelope caller,
            com.bkanent.common.listing.StudioListingApplication.Delegation delegation) {
        throw new com.bkanent.common.rag.RagException(com.bkanent.common.rag.RagErrorCode.DEPENDENCY_UNAVAILABLE);
    }

    /** 只读单套管理态房源；旧服务或未启用 V3 的环境不回退到在售检索。 */
    /** 预约读取/原人工取消的定向回执；旧服务默认不可用。 */
    default com.bkanent.common.viewing.StudioViewingAppointment.Reply readStudioViewingAppointment(
            com.bkanent.common.viewing.StudioViewingAppointment.Request request,RagAuthEnvelope caller,AuthzResponse auth){
        throw new com.bkanent.common.rag.RagException(com.bkanent.common.rag.RagErrorCode.DEPENDENCY_UNAVAILABLE);
    }

    default com.bkanent.common.listing.StudioManagedListingRef.Reply readStudioManagedListing(
            com.bkanent.common.listing.StudioManagedListingRef.Request request, RagAuthEnvelope caller, AuthzResponse auth) {
        throw new com.bkanent.common.rag.RagException(com.bkanent.common.rag.RagErrorCode.DEPENDENCY_UNAVAILABLE);
    }
    /** 仅由 Interview 走本次签入的原交易资格读取；旧服务明确不可用。 */
    default com.bkanent.common.interview.OwnerTradeInterview.TradeReply ownerTradeInterview(
            com.bkanent.common.interview.OwnerTradeInterview.TradeRequest request,
            com.bkanent.common.rag.RagAuthEnvelope authentication,com.bkanent.common.authz.AuthzResponse authorization) {
        throw new com.bkanent.common.rag.RagException(com.bkanent.common.rag.RagErrorCode.DEPENDENCY_UNAVAILABLE);
    }
    /** V3 仅重新核验本次明确指定的原成交；未升级提供方默认拒绝。 */
    default com.bkanent.common.interview.OwnerTradeInterview.TradeReply studioOwnerTradeSource(
            com.bkanent.common.interview.OwnerTradeInterview.TradeRequest request,
            com.bkanent.common.rag.RagAuthEnvelope authentication,com.bkanent.common.authz.AuthzResponse authorization,com.bkanent.common.interview.StudioOwnerTrade.Access access) {
        throw new com.bkanent.common.rag.RagException(com.bkanent.common.rag.RagErrorCode.DEPENDENCY_UNAVAILABLE);
    }

    /** 仅真实 Customer 原买方匹配、独立 Listing 读取权限下的在售源，未升级旧制品明确不可用。 */
    default com.bkanent.common.listing.ListingBuyerMatchRead.Reply buyerMatchRead(
            com.bkanent.common.rag.RagContextAuthorizedBuyerMatchReadRequest request,RagAuthEnvelope authentication){
        throw new com.bkanent.common.rag.RagException(com.bkanent.common.rag.RagErrorCode.DEPENDENCY_UNAVAILABLE);
    }

    default com.bkanent.common.listing.ListingBuyerMatchRead.Reply buyerMatchRecordCheck(
            com.bkanent.common.rag.RagAuthorizedBuyerMatchRecordCheck request,RagAuthEnvelope authentication,AuthzResponse authorization){
        throw new com.bkanent.common.rag.RagException(com.bkanent.common.rag.RagErrorCode.DEPENDENCY_UNAVAILABLE);
    }

    ListingBusinessResponse<ListingSourceSnapshot> search(
            RagAuthorizedListingBusinessSearchRequest request, RagAuthEnvelope authentication, AuthzResponse authorization);
    ListingBusinessResponse<ListingSnapshotBatchReadItem> batchRead(
            RagAuthorizedListingBusinessBatchReadRequest request, RagAuthEnvelope authentication, AuthzResponse authorization);
    ListingBusinessResponse<ListingSnapshotBatchReadItem> batchReadContext(
            RagContextAuthorizedListingBusinessBatchReadRequest request, RagAuthEnvelope authentication);
    ListingMarketingCandidatePage marketingCandidates(RagContextAuthorizedMarketingCandidatesRequest request, RagAuthEnvelope authentication);
    ListingMarketingCandidatePage.Item checkMarketingCandidate(RagContextAuthorizedMarketingCandidateCheckRequest request,
                                                             RagAuthEnvelope authentication);
    default com.bkanent.common.listing.ListingMarketingCaseAlternatives marketingCaseAlternatives(
            com.bkanent.common.rag.RagContextAuthorizedMarketingCaseAlternativesRequest request, RagAuthEnvelope authentication) {
        throw new com.bkanent.common.rag.RagException(com.bkanent.common.rag.RagErrorCode.DEPENDENCY_UNAVAILABLE);
    }
    /** 仅 Marketing 原受理件发送前的精确验证；旧制品不支持时拒绝而非回退读接口。 */
    default boolean checkAcceptedPublication(com.bkanent.common.rag.ListingAcceptedPublicationCheck request,
            RagAuthEnvelope authentication,AuthzResponse authorization,com.bkanent.common.authz.RequestBinding ingress) {
        throw new com.bkanent.common.rag.RagException(com.bkanent.common.rag.RagErrorCode.DEPENDENCY_UNAVAILABLE);
    }
    default com.bkanent.common.rag.ListingTradeCaseStatusCheck.Status tradeCaseStatus(
            com.bkanent.common.rag.ListingTradeCaseStatusCheck request,RagAuthEnvelope authentication) {
        throw new com.bkanent.common.rag.RagException(com.bkanent.common.rag.RagErrorCode.DEPENDENCY_UNAVAILABLE);
    }
    default boolean recommendationVersionsCurrent(com.bkanent.common.rag.RagAuthorizedListingRecommendationCheckRequest request,
            RagAuthEnvelope authentication,AuthzResponse authorization){
        throw new com.bkanent.common.rag.RagException(com.bkanent.common.rag.RagErrorCode.DEPENDENCY_UNAVAILABLE);
    }
    ListingBusinessResponse<ListingSnapshotCheckItem> check(
            RagAuthorizedListingBusinessCheckRequest request, RagAuthEnvelope authentication, AuthzResponse authorization);
}
