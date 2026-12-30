package com.bkanent.common.rag;

import java.io.Serializable;
import java.util.Set;

/** 仅传不可变的事件引用，目标和一次性请求号。正文和主体由 Memory 从本地投影核验。 */
public record RagIndexAuthorizationRequest(int contractVersion, String requestId, String eventId,
        String spaceId, String target, RagCandidateReference reference) implements Serializable {
    private static final long serialVersionUID = 1L;

    public RagIndexAuthorizationRequest {
        RagContract.require(contractVersion == RagContract.VERSION, "contractVersion");
        requestId = RagContract.text(requestId, "requestId");
        eventId = RagContract.text(eventId, "eventId");
        spaceId = RagContract.text(spaceId, "spaceId");
        RagContract.require(reference != null && target != null && Set.of("KEYWORD", "VECTOR").contains(target), "target");
    }

    @Override public String toString() { return "RagIndexAuthorizationRequest[REDACTED]"; }
}
