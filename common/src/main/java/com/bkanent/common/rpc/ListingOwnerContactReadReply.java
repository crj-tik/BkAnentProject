package com.bkanent.common.rpc;
import com.bkanent.common.rag.RagAuthEnvelope;
import java.io.Serializable;
import java.util.List;

/** 内部签名真源；原源编号只供 Customer 校验，不直接返回给用户。 */
public record ListingOwnerContactReadReply(String requestId,long listingId,long version,long sourceId,
        long companyId,long currentActor,long currentBroker,boolean own,boolean canCorrect,List<Owned> owned,
        RagAuthEnvelope proof) implements Serializable {
    public record Owned(long listingId,long version,String title,String status) implements Serializable {}
    public ListingOwnerContactReadReply {owned=List.copyOf(owned);}
    @Override public String toString(){return "ListingOwnerContactReadReply[受限]";}
}
