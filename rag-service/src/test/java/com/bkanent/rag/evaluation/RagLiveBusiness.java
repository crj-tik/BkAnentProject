package com.bkanent.rag.evaluation;

import com.bkanent.common.rag.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.util.*;

import static com.bkanent.rag.evaluation.RagDataset.JSON;

/** 原版业务边界。身份由正式入口独立取得，查询体不带主体、凭据、答案或物理目标。 */
final class RagLiveBusiness {
    static final String BASE = "b2b838bb7adfc2950cf6f6fca618a9c596b05bc8";
    static final String AGENT = "/agent/rag/listings/query";
    static final String MEMORY = "/internal/memory/rag/search";
    static final String PRIVATE = "memory.v2.preference-history.marketing.marketing-agent";

    static Optional<ObjectNode> agentBody(RagSearchRequest raw) {
        var q = raw.normalized();
        if (!RagDataset.SPACE.equals(q.spaceId()) || q.requestedMode() != RagSearchMode.HYBRID_RERANK
                || q.failurePolicy() != RagFailurePolicy.STRICT || q.rerankCandidates() != Math.min(500, q.recall().capacity())
                || !q.fusion().equals(new RagFusionOptions(null, null, null, null).normalized())) {
            return Optional.empty();
        }
        var body = JSON.createObjectNode().put("query", q.query()).put("topK", q.candidateLimit())
                .put("keywordTopK", q.recall().keywordCandidates()).put("vectorTopK", q.recall().vectorCandidates());
        for (var filter : q.filters()) {
            String key = switch (filter.field() + "/" + filter.op()) {
                case "layout/EQ" -> "layout";
                case "region/CONTAINS_CI" -> "region";
                case "area/GTE" -> "minArea";
                case "area/LTE" -> "maxArea";
                case "totalPrice/GTE" -> "minTotalPrice";
                case "totalPrice/LTE" -> "maxTotalPrice";
                default -> null;
            };
            // 原版没有 listingId 参数。任何无法表达的条件都禁止删掉后重试。
            if (key == null || body.has(key)) return Optional.empty();
            var value = filter.value();
            if (key.equals("region") || key.equals("layout")) {
                if (value.type() != RagValueType.STRING || value.scalar().isBlank()) return Optional.empty();
                body.put(key, value.scalar());
            } else {
                if (value.type() != RagValueType.NUMBER) return Optional.empty();
                body.put(key, new BigDecimal(value.scalar()));
            }
        }
        return Optional.of(body);
    }

    static void require(boolean valid, String field) {
        if (!valid) throw new IllegalArgumentException(field);
    }

    /** Agent 的 retrieval 已经过真源过滤，只能与 DOMAIN 核对。RETURN 须另采 RAG RPC 出口。 */
    static List<RagCandidate> domain(RagSearchRequest request, String lastRpc, JsonNode response) throws Exception {
        require(response.required("success").isBoolean() && response.get("success").booleanValue()
                && "0".equals(response.required("code").textValue()), "agentStatus");
        var data = response.required("data");
        require(request.query().equals(data.required("query").textValue()), "agentQuery");
        var retrieval = JSON.treeToValue(data.required("retrieval"), RagSearchResponse.class);
        var matches = data.required("matches");
        require(lastRpc.equals(retrieval.requestId()) && request.spaceId().equals(retrieval.spaceId())
                && retrieval.requestedMode() == request.requestedMode() && retrieval.effectiveMode() == request.requestedMode()
                && "rrf-v1".equals(retrieval.strategyVersion()) && !retrieval.degraded() && retrieval.failedStages().isEmpty()
                && matches.isArray() && matches.size() == retrieval.candidates().size()
                && matches.size() <= request.candidateLimit(), "agentResult");
        var seen = new HashSet<String>();
        var context = new StringJoiner("\n");
        for (int i = 0; i < matches.size(); i++) {
            var match = matches.get(i);
            var c = retrieval.candidates().get(i);
            var id = match.required("listingId");
            require(id.isIntegralNumber() && id.canConvertToLong() && RagDocumentIds.listing(id.longValue()).equals(c.documentId())
                    && id.asText().equals(c.sourceId()) && "LISTING".equals(c.sourceType()) && seen.add(c.documentId())
                    && c.metadata().isEmpty() && c.content().equals(match.required("content").textValue())
                    && JSON.valueToTree(c.sources()).equals(match.required("recallSources"))
                    && JSON.valueToTree(c.keywordScore()).equals(match.required("keywordScore"))
                    && JSON.valueToTree(c.vectorScore()).equals(match.required("vectorScore"))
                    && JSON.valueToTree(c.rawRerankScore()).equals(match.required("rerankScore")), "domainMatch");
            context.add(c.content());
        }
        require(context.toString().equals(data.required("assembledContext").textValue()), "domainContext");
        return retrieval.candidates();
    }
}
