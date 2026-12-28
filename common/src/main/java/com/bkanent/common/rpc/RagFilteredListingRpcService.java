package com.bkanent.common.rpc;

import com.bkanent.common.rag.*;

/** 独立候选的受限签名入口。原房源 RPC 及序列化契约保持不变。 */
public interface RagFilteredListingRpcService {
    RagListingSearchResponse search(RagSearchRequest request, RagAuthEnvelope authentication,
                                    RagCredentialContext credentials);
}
