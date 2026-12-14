package com.bkanent.common.rag;

import java.io.Serializable;

/** 仅绑定一次真实性审核及冻结的业主身份修订，不接收档案内容。 */
public record ListingApprovalOwnerCheckRequest(int contractVersion, String requestId, long companyId, long listingId,
        String applicationId, long submittedVersion, String reviewRequestId, long ownerCustomerId,
        long ownerIdentityRevision, String authorizationEvidenceHash) implements Serializable {
    private static final long serialVersionUID = 1L;
    public static final int VERSION = 1;
    public static final int MAX_PROOF_SECONDS = 5;
    public static final String REVIEW_OPERATION = "listing.application.review";

    public ListingApprovalOwnerCheckRequest {
        RagContract.require(contractVersion == VERSION && companyId > 0 && listingId > 0 && ownerCustomerId > 0
                && submittedVersion >= 0 && ownerIdentityRevision >= 0, "scope");
        RagContract.require(RagContract.text(requestId, "requestId").length() <= 128
                && RagContract.text(reviewRequestId, "reviewRequestId").length() <= 128, "requestId");
        RagContract.require(applicationId != null && applicationId.matches("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")
                && authorizationEvidenceHash != null && authorizationEvidenceHash.matches("[0-9a-f]{64}"), "evidence");
    }
}
