package com.bkanent.memory.rpc;

import com.bkanent.common.rag.*;
import com.bkanent.common.rpc.RagIndexAuthorizationRpcService;
import com.bkanent.memory.service.MemoryRagCandidateAuthorizationService;
import com.bkanent.memory.service.MemoryRagSecurity;
import org.apache.dubbo.config.annotation.DubboService;

@DubboService(parameters = {"serialization", "fastjson2ctor"})
public class RagIndexAuthorizationRpcServiceImpl implements RagIndexAuthorizationRpcService {
    private final MemoryRagSecurity security;
    private final MemoryRagCandidateAuthorizationService authorization;

    public RagIndexAuthorizationRpcServiceImpl(MemoryRagSecurity security, MemoryRagCandidateAuthorizationService authorization) {
        this.security = security;
        this.authorization = authorization;
    }

    @Override public RagAuthEnvelope authorizeIndex(RagIndexAuthorizationRequest request, RagAuthEnvelope authentication) {
        security.verifyIndexCaller(request, authentication);
        if (!authorization.currentForIndex(request)) throw new RagException(RagErrorCode.FORBIDDEN, "indexSource");
        // 回查等待可能跨过有效期。签发前再验一次，不为已过期调用续期。
        return security.indexReceipt(request, authentication);
    }
}
