package com.bkanent.common.rag;

import java.io.Serializable;

/** 仅核服务端已受理申请的一笔现行挂牌，不携带读权或原人会话。 */
public record ListingAcceptedPublicationCheck(int version,String requestId,String applicationId,String commandId,
        long company,long department,long issuer,long applicant,long listing,long listingVersion,String sourceHash,
        String authorizationEvidenceHash,String ingressHash,String credentialDigest) implements Serializable {
    public static final String MARKETING="marketing-content-service";
    public static final String OPERATION="marketing.campaign.publish";
    public static final String ROOT="/marketing/publication/v2/applications/";
    public ListingAcceptedPublicationCheck {
        RagContract.require((version==1||version==2)&&company>0&&department>0&&issuer>0&&applicant>0&&issuer!=applicant
                &&listing>0&&listingVersion>=0,"application publication");
        for(var id:new String[]{requestId,applicationId,commandId})
            RagContract.require(id!=null&&id.matches("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}"),"id");
        for(var hash:new String[]{sourceHash,authorizationEvidenceHash,ingressHash,credentialDigest})
            RagContract.require(hash!=null&&hash.matches("[0-9a-f]{64}"),"hash");
    }
    public static String path(String applicationId,String commandId) {
        return path(applicationId,commandId,1);
    }
    public static String path(String applicationId,String commandId,int version) {
        return ROOT+applicationId+(version==2?"/site-display-confirmations/":"/queue-confirmations/")+commandId;
    }
    @Override public String toString(){return "ListingAcceptedPublicationCheck[受限]";}
}
