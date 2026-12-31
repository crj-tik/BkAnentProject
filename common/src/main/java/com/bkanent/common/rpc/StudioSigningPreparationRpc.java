package com.bkanent.common.rpc;
import com.bkanent.common.authz.*;
import com.bkanent.common.listing.StudioSigningPreparation.*;
import com.bkanent.common.rag.RagAuthEnvelope;
/** 不开放正式申报、审核、任何一方的代确认。 */
public interface StudioSigningPreparationRpc{
    Reply execute(Target t,StudioScopedAction.Command c,StudioScopedAction.Delegation grant,RagAuthEnvelope caller);
    Reply read(Read q,RagAuthEnvelope caller,AuthzResponse auth);
}
