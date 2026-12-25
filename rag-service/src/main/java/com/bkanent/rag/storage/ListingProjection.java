package com.bkanent.rag.storage;

import com.bkanent.common.rag.RagErrorCode;
import com.bkanent.common.rag.RagException;
import com.bkanent.rag.index.IndexDocument;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/** 从已复核的最新事件生成完整投影。删除事件也参与查验，两个物理目标都应查无此键。 */
public record ListingProjection(IndexDocument document, String vectorDigest) {
    private static final ObjectMapper JSON = new ObjectMapper();

    public boolean deleted() { return document.document() == null; }

    public void verify(RagSpaceDefinition space, String content, JsonNode metadata) {
        if (deleted() || !document.document().content().equals(content)
                || !metadata.path("projectionVersion").isIntegralNumber()) throw mismatch();
        JsonNode expected = JSON.valueToTree(ProjectionCodec.metadata(document, space));
        // 不能仅比较索引声称的 contentHash。正文、来源、过滤字段及完整版本也必须一致。
        if (!expected.equals((a, b) -> {
            if (a.isNumber() && b.isNumber()) return a.decimalValue().compareTo(b.decimalValue());
            return a.equals(b) ? 0 : 1;
        }, metadata)) throw mismatch();
    }

    static RagException mismatch() {
        return new RagException(RagErrorCode.SPACE_NOT_READY, "listingProjection");
    }

    @Override public String toString() { return "ListingProjection[redacted]"; }
}
