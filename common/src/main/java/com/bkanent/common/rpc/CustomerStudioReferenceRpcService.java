package com.bkanent.common.rpc;

import com.bkanent.common.authz.AuthzResponse;
import com.bkanent.common.customer.StudioCustomerRef;
import com.bkanent.common.rag.RagAuthEnvelope;

/** 仅 V3 明确原档及项目关系引用，不复用旧的通用客户查询或房源送审核验。 */
public interface CustomerStudioReferenceRpcService {
    StudioCustomerRef.Reply readStudioCustomerRef(StudioCustomerRef.Request request,
            RagAuthEnvelope caller, AuthzResponse authorization);
}
