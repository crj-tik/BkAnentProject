package com.bkanent.common.rag;

import com.bkanent.common.listing.ListingBuyerMatchRead;
import java.io.Serializable;

/** 当前 HTTP 本人授权下的原匹配记录逐套复查，仅允许 exact check。 */
public record RagAuthorizedBuyerMatchRecordCheck(int contractVersion,String requestId,long customerId,
        String matchOperation,ListingBuyerMatchRead.Query query,String authorizationEvidenceHash,boolean history) implements Serializable {
    public RagAuthorizedBuyerMatchRecordCheck(int contractVersion,String requestId,long customerId,String matchOperation,
            ListingBuyerMatchRead.Query query,String authorizationEvidenceHash){
        this(contractVersion,requestId,customerId,matchOperation,query,authorizationEvidenceHash,false);
    }
    public RagAuthorizedBuyerMatchRecordCheck {
        RagContract.version(contractVersion);
        RagContract.require(requestId!=null&&requestId.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}"),"requestId");
        RagContract.require(customerId>0&&("customer.match.own".equals(matchOperation)||"customer.match.all".equals(matchOperation)),"matchOperation");
        RagContract.require(query!=null&&query.check()&&query.cursor()==null,"exactCheck");
        RagContract.require(authorizationEvidenceHash!=null&&authorizationEvidenceHash.matches("[0-9a-f]{64}"),"authorizationEvidenceHash");
    }
    @Override public String toString(){return "BuyerMatchRecordCheck[REDACTED]";}
}
