package com.bkanent.common.rag;
import java.io.Serializable;
import java.util.List;

/** 仅核当前已登录用户在指定房源的共同业主联系资料用途，不是通用原档读取。 */
public record ListingOwnerContactReadRequest(int version,String requestId,long listingId,List<Long> sourceIds,
        boolean correction,String authorizationEvidenceHash,String ingressHash,String credentialDigest) implements Serializable {
    public static final int VERSION=1;
    public static final String OWN="customer.owner.contact.update.own";
    public static final String ALL="customer.owner.contact.update.all";
    public ListingOwnerContactReadRequest {
        RagContract.version(version);
        RagContract.require(RagContract.text(requestId,"requestId").length()<=128&&listingId>0,"listingId");
        RagContract.require(sourceIds!=null&&sourceIds.size()<=200&&sourceIds.stream().allMatch(x->x!=null&&x>0)
            &&sourceIds.stream().distinct().count()==sourceIds.size(),"sourceIds");
        sourceIds=List.copyOf(sourceIds);
        for(String hash:new String[]{authorizationEvidenceHash,ingressHash,credentialDigest})
            RagContract.require(hash!=null&&hash.matches("[0-9a-f]{64}"),"hash");
    }
    public static String path(long listingId){return "/customers/listings/"+listingId+"/shared-owner-contact";}
    @Override public String toString(){return "ListingOwnerContactReadRequest[受限]";}
}
