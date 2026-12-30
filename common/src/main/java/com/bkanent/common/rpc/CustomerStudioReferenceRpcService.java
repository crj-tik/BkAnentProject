package com.bkanent.common.rpc;

import com.bkanent.common.authz.AuthzResponse;
import com.bkanent.common.customer.StudioCustomerRef;
import com.bkanent.common.rag.RagAuthEnvelope;

/** 仅 V3 明确原档及项目关系引用，不复用旧的通用客户查询或房源送审核验。 */
public interface CustomerStudioReferenceRpcService {
    /** 仅本人实看原记录/反馈的精确回执读取，旧提供方默认不可用。 */
    default com.bkanent.common.viewing.StudioViewingHuman.Reply readStudioViewingHuman(
            com.bkanent.common.viewing.StudioViewingHuman.Request request,RagAuthEnvelope caller,AuthzResponse authorization){
        throw new com.bkanent.common.rag.RagException(com.bkanent.common.rag.RagErrorCode.DEPENDENCY_UNAVAILABLE);
    }

    StudioCustomerRef.Reply readStudioCustomerRef(StudioCustomerRef.Request request,
            RagAuthEnvelope caller, AuthzResponse authorization);
}
