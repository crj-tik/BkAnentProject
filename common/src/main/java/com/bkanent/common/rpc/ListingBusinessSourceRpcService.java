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
    /** 仅 Marketing 原受理件发送前的精确验证；旧制品不支持时拒绝而非回退读接口。 */
    default boolean checkAcceptedPublication(com.bkanent.common.rag.ListingAcceptedPublicationCheck request,
            RagAuthEnvelope authentication,AuthzResponse authorization,com.bkanent.common.authz.RequestBinding ingress) {
        throw new com.bkanent.common.rag.RagException(com.bkanent.common.rag.RagErrorCode.DEPENDENCY_UNAVAILABLE);
    }
    default com.bkanent.common.rag.ListingTradeCaseStatusCheck.Status tradeCaseStatus(
            com.bkanent.common.rag.ListingTradeCaseStatusCheck request,RagAuthEnvelope authentication) {
        throw new com.bkanent.common.rag.RagException(com.bkanent.common.rag.RagErrorCode.DEPENDENCY_UNAVAILABLE);
    }
    ListingBusinessResponse<ListingSnapshotCheckItem> check(
            RagAuthorizedListingBusinessCheckRequest request, RagAuthEnvelope authentication, AuthzResponse authorization);
}
