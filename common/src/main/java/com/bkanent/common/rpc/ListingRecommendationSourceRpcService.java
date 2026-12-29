package com.bkanent.common.rpc;
import com.bkanent.common.authz.CallerProof;
import com.bkanent.common.listing.ListingBuyerMatchRead;
import com.bkanent.common.listing.RecommendationSelectionSource.CandidatesQuery;

/** 推荐工件之外同条件的当前候选页，不另造通用搜索或报告。 */
public interface ListingRecommendationSourceRpcService {
    ListingBuyerMatchRead.Reply candidates(CandidatesQuery request,CallerProof proof);
    default com.bkanent.common.listing.RecommendationSelectionSource.StudioComparisonReply createStudioComparison(
            com.bkanent.common.listing.RecommendationSelectionSource.StudioComparisonQuery request,CallerProof proof){
        throw new com.bkanent.common.authz.AuthzException(com.bkanent.common.authz.AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
    }
    default com.bkanent.common.listing.RecommendationSelectionSource.HistoryReply history(
            com.bkanent.common.listing.RecommendationSelectionSource.HistoryQuery request,CallerProof proof){
        throw new com.bkanent.common.authz.AuthzException(com.bkanent.common.authz.AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
    }
}
