package com.bkanent.common.rag;

import com.bkanent.common.listing.ListingSnapshotCheckRequest;
import java.io.Serializable;

/** 仅推荐已存来源的当前在售和版本核验，不返回房源正文。 */
public record RagAuthorizedListingRecommendationCheckRequest(int contractVersion,String requestId,
        ListingSnapshotCheckRequest request,String authorizationEvidenceHash) implements Serializable{
    public RagAuthorizedListingRecommendationCheckRequest {
        RagContract.version(contractVersion);
        RagContract.require(requestId!=null&&requestId.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}"),"requestId");
        RagContract.require(request!=null&&request.refs()!=null&&request.refs().size()<=10&&
                com.bkanent.common.listing.ListingBusinessResponse.VERSION.equals(request.contractVersion()),"request");
        RagContract.require(authorizationEvidenceHash!=null&&authorizationEvidenceHash.matches("[0-9a-f]{64}"),"authorizationEvidenceHash");
    }
}
