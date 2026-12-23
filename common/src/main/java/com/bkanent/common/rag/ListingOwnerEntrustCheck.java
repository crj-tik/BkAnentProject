package com.bkanent.common.rag;

import java.io.Serializable;

/** 只核一笔既有业主委托与房源的归属关系；不授予房源读取或挂牌操作。 */
public record ListingOwnerEntrustCheck(int contractVersion, String requestId, long customerId,
                                       long ownerUserId, long entrustId, long listingId,
                                       String authorizationEvidenceHash, String ingressHash,
                                       String credentialDigest) implements Serializable {
    public static final int VERSION = 1;
    public static final String CUSTOMER = "customer-service";
    public static final String OWN = "customer.entrust.write.own";
    public static final String ALL = "customer.entrust.write.all";

    public ListingOwnerEntrustCheck {
        RagContract.version(contractVersion);
        RagContract.require(RagContract.text(requestId, "requestId").length() <= 128
                && customerId > 0 && ownerUserId > 0 && entrustId > 0 && listingId > 0, "entrust");
        for (String hash : new String[]{authorizationEvidenceHash, ingressHash, credentialDigest})
            RagContract.require(hash != null && hash.matches("[a-f0-9]{64}"), "hash");
    }

    public static String path(long customerId) { return "/customers/" + customerId + "/entrusts"; }
    @Override public String toString() { return "ListingOwnerEntrustCheck[受限]"; }
}
