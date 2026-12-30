package com.bkanent.common.rpc;

import com.bkanent.common.rag.*;

/** 每次私有投影写入都须取得独立签名的短期许可。拒绝时不签发回执。 */
public interface RagIndexAuthorizationRpcService {
    RagAuthEnvelope authorizeIndex(RagIndexAuthorizationRequest request, RagAuthEnvelope authentication) throws RagException;
}
