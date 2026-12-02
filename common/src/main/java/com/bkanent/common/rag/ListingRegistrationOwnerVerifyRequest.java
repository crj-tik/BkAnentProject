package com.bkanent.common.rag;

import java.io.Serializable;

/** 首次登记尚无房源编号，由登记命令及其事实摘要限定核验用途。 */
public record ListingRegistrationOwnerVerifyRequest(int contractVersion, String requestId,
                                                     String registrationCommandId, String registrationFactsHash,
                                                     long ownerCustomerId, String authorizationEvidenceHash)
        implements Serializable {
    private static final long serialVersionUID = 1L;
    public static final int VERSION = 2;
    public static final String OPERATION = "listing.create";

    public ListingRegistrationOwnerVerifyRequest {
        RagContract.require(contractVersion == VERSION, "contractVersion");
        RagContract.require(RagContract.text(requestId, "requestId").length() <= 128, "requestId");
        RagContract.require(RagContract.text(registrationCommandId, "registrationCommandId").length() <= 128,
                "registrationCommandId");
        RagContract.require(registrationFactsHash != null && registrationFactsHash.matches("[0-9a-f]{64}"),
                "registrationFactsHash");
        RagContract.require(ownerCustomerId > 0, "ownerCustomerId");
        RagContract.require(authorizationEvidenceHash != null && authorizationEvidenceHash.matches("[0-9a-f]{64}"),
                "authorizationEvidenceHash");
    }
}
