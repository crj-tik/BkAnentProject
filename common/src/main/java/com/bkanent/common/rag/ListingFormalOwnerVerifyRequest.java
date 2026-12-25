package com.bkanent.common.rag;

import java.io.Serializable;

/** 1.7 仅现有原房源登记/结构化物理房身份绑定使用的正式业主窄核验。 */
public record ListingFormalOwnerVerifyRequest(int contractVersion,String requestId,String operation,
        String commandId,String factsHash,Long listingId,Long listingVersion,long ownerCustomerId,long companyId,
        String authorizationEvidenceHash) implements Serializable {
    public static final int VERSION=1;
    public ListingFormalOwnerVerifyRequest {
        RagContract.require(contractVersion==VERSION,"contractVersion");
        RagContract.require(RagContract.text(requestId,"requestId").length()<=128,"requestId");
        RagContract.require(RagContract.text(commandId,"commandId").length()<=128,"commandId");
        RagContract.require(factsHash!=null && factsHash.matches("[0-9a-f]{64}"),"factsHash");
        RagContract.require(ownerCustomerId>0 && companyId>0,"source");
        RagContract.require(authorizationEvidenceHash!=null && authorizationEvidenceHash.matches("[0-9a-f]{64}"),"authorizationEvidenceHash");
        // 登记尚无挂牌ID，补正绑定必须是现有原挂牌及当前版本；不能借其它操作查主体。
        RagContract.require("listing.create".equals(operation) && listingId==null && listingVersion==null
                || "listing.update.own".equals(operation) && listingId!=null && listingId>0 && listingVersion!=null && listingVersion>=0,
                "operation");
    }
}
