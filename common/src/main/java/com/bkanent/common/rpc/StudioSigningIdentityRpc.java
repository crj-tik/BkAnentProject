package com.bkanent.common.rpc;
import com.bkanent.common.authz.*;
import com.bkanent.common.listing.StudioSigningPreparation.*;
import com.bkanent.common.rag.RagAuthEnvelope;
/** 精确双方核验。写和读使用独立证明，不接收原始身份证件。 */
public interface StudioSigningIdentityRpc{
    PairReply check(Parties p,StudioScopedAction.Command c,StudioScopedAction.Delegation grant,RagAuthEnvelope caller);
    PairReply read(Parties p,Read request,AuthzResponse auth,RagAuthEnvelope caller);
}
