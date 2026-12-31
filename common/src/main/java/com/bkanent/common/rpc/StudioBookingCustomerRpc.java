package com.bkanent.common.rpc;
import com.bkanent.common.authz.StudioScopedAction.*;
import com.bkanent.common.rag.RagAuthEnvelope;
/** 只核实本次预约的确切业务来源，不提供通用客户读取。 */
public interface StudioBookingCustomerRpc {
    Result confirm(Command c,RagAuthEnvelope call,Delegation grant);
    record Result(String originalRequestHash,long buyerId,RagAuthEnvelope proof) implements java.io.Serializable {}
}
