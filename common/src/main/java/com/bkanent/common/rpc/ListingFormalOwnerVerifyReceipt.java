package com.bkanent.common.rpc;
import com.bkanent.common.rag.RagAuthEnvelope;
import java.io.Serializable;

/** 已授权的原源是否有当前正式身份证据；不返证件、人员资料或目标人 ID。 */
public record ListingFormalOwnerVerifyReceipt(boolean accessible,String attestationRef,Long sourceIdentityRevision,RagAuthEnvelope proof) implements Serializable {
    public ListingFormalOwnerVerifyReceipt {
        if (proof==null || (attestationRef==null)!=(sourceIdentityRevision==null) || attestationRef!=null && (!accessible || !attestationRef.matches("[0-9a-f-]{36}") || sourceIdentityRevision<0))
            throw new IllegalArgumentException("Invalid formal owner evidence");
    }
}
