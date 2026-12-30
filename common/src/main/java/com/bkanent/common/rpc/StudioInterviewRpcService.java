package com.bkanent.common.rpc;

import com.bkanent.common.authz.AuthzResponse;
import com.bkanent.common.interview.StudioInterview.*;

/** 仅 V3 原治理动作的精确调用和回执读回；不签发凭据、不确认题、不邀请受访者。 */
public interface StudioInterviewRpcService {
    SelectionReply resolve(Selection request,AuthzResponse authorization,Proof proof);
    FactReply apply(Command request,AuthzResponse authorization,Proof proof);
    FactReply receipt(Lookup request,AuthzResponse authorization,Proof proof);
}
