package com.bkanent.common.rag;

import java.io.Serializable;

/** 普通管理请求的业主绑定核验。用途由类型及签名域固定。 */
public record ListingOwnerBindingVerifyRequest(int contractVersion, String requestId, String changeRequestId,
                                               long listingId, Long listingVersion, long ownerCustomerId,
                                               String authorizationEvidenceHash) implements Serializable {
    private static final long serialVersionUID = 1L;
    public static final int VERSION = 2;
    public static final String OPERATION = "listing.update.own";

    public ListingOwnerBindingVerifyRequest {
        RagContract.require(contractVersion == VERSION, "contractVersion");
        RagContract.require(RagContract.text(requestId, "requestId").length() <= 128, "requestId");
        RagContract.require(RagContract.text(changeRequestId, "changeRequestId").length() <= 128, "changeRequestId");
        RagContract.require(listingId > 0 && listingVersion != null && listingVersion >= 0 && ownerCustomerId > 0,
                "target");
        RagContract.require(authorizationEvidenceHash != null && authorizationEvidenceHash.matches("[0-9a-f]{64}"),
                "authorizationEvidenceHash");
    }
}
