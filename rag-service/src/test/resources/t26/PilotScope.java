package com.bkanent.rag.retrieval;

import com.bkanent.common.rag.RagFailurePolicy;
import com.bkanent.common.rag.RagSearchMode;
import com.bkanent.common.rag.RagSearchRequest;

import java.util.Set;

/** 只给本地试点夹具使用。固定分组来自调用方的会话，补取不随新请求编号重新抽签。 */
public record PilotScope(int percent) {
    public PilotScope {
        if (!Set.of(0, 5, 25, 100).contains(percent)) throw new IllegalArgumentException("未知档位");
    }

    public boolean selected(int slot, RagSearchRequest request) {
        if (slot < 0 || slot >= 100) throw new IllegalArgumentException("无效会话分组");
        if (slot >= percent || !"listing.knowledge".equals(request.spaceId())
                || request.failurePolicy() != RagFailurePolicy.STRICT
                || request.requestedMode() != RagSearchMode.HYBRID_RERANK) return false;
        return switch (RagListingQuery.parse(request.query()).kind()) {
            case SAME, INDEPENDENT -> true;
            default -> false;
        };
    }
}
