package com.bkanent.common.rpc;
import com.bkanent.common.authz.AuthzResponse;
import com.bkanent.common.interview.StudioInterview.Proof;
import com.bkanent.common.interview.StudioOwnerTrade.*;
/** 只核实正式卖方原交易或开立原场次；不发送邀请或代替作答。 */
public interface StudioOwnerTradeRpcService {
    Reply apply(Access access,AuthzResponse auth,Proof proof);
    Reply inspect(Target target,Long sessionId,String expectedKey,AuthzResponse auth,Proof proof);
}
