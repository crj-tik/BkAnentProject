package com.bkanent.common.rag;

import java.io.Serializable;

/** 普通咨询只向房源域提供目标编号和原签名授权摘要，不需要伪造 Agent 运行。 */
public record ListingDirectInquiryVerifyRequest(int contractVersion, String requestId, long listingId,
                                                 String authorizationEvidenceHash) implements Serializable {
    public static final int VERSION = 1;

    public ListingDirectInquiryVerifyRequest {
        RagContract.version(contractVersion);
        RagContract.require(RagContract.text(requestId, "requestId").length() <= 128 && listingId > 0, "inquiry");
        RagContract.require(authorizationEvidenceHash != null && authorizationEvidenceHash.matches("[a-f0-9]{64}"),
                "authorizationEvidenceHash");
    }
}
