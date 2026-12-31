package com.bkanent.common.rpc;
import com.bkanent.common.authz.StudioScopedAction.*;
import com.bkanent.common.rag.RagAuthEnvelope;
/** 仅限原工作获准的本次预约，不包含取消、实看或反馈。 */
public interface StudioBookingRpc {
    Result book(Command c,RagAuthEnvelope call,Delegation grant);
    record Result(String appointmentId,RagAuthEnvelope proof) implements java.io.Serializable {}
}
