package com.bkanent.rag.rpc;

import com.bkanent.common.rag.*;
import com.bkanent.common.rpc.MemoryRagRetrievalRpcService;
import com.bkanent.rag.retrieval.RagRetrievalService;
import com.bkanent.rag.security.RagAccessControl;
import org.apache.dubbo.config.annotation.DubboService;

/** Dedicated internal memory-search route with a non-user service signature and mandatory memory scope. */
@DubboService(parameters = {"serialization", "fastjson2ctor"})
public class MemoryRagRetrievalRpcServiceImpl implements MemoryRagRetrievalRpcService {
    private final RagAccessControl access;
    private final RagRetrievalService retrieval;

    public MemoryRagRetrievalRpcServiceImpl(RagAccessControl access, RagRetrievalService retrieval) {
        this.access = access;
        this.retrieval = retrieval;
    }

    @Override public RagSearchResponse search(RagSearchRequest request, RagAuthEnvelope authentication,
            MemoryRagAuthorizationScope scope) {
        if (request == null) throw new RagException(RagErrorCode.INVALID_ARGUMENT, "request");
        return access.withMemoryAccess(request.normalized(), authentication, scope,
                mandatory -> retrieval.search(request, mandatory, scope));
    }
}
