package com.bkanent.agent.mcp;

import com.bkanent.agent.mcp.model.AgentMcpCallResult;
import com.bkanent.common.marketing.campaign.CampaignDataMode;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.spec.McpSchema;
import java.util.Map;
import java.time.LocalDateTime;

final class MarketingMcpResult {
    private static final String DRAFT = "createMarketingContentDraft";
    private static final String RECEIPT = "getMarketingCampaignReceipt";
    private MarketingMcpResult() { }

    static boolean supports(String server, String tool) {
        return "marketing-mcp-server".equals(server) && (DRAFT.equals(tool) || RECEIPT.equals(tool));
    }

    static AgentMcpCallResult read(ObjectMapper json, String server, String tool, Map<String, Object> arguments,
                                   McpSchema.CallToolResult result) {
        if (result == null || Boolean.TRUE.equals(result.isError())) throw invalid();
        final JsonNode payload;
        try {
            // 固定 SDK 的结构化返回优先；旧桥接仅允许单条真正的 JSON 文本。
            if (result.structuredContent() != null) {
                payload = json.valueToTree(result.structuredContent());
            } else if (result.content() != null && result.content().size() == 1
                    && result.content().get(0) instanceof McpSchema.TextContent text) {
                payload = json.readerFor(JsonNode.class).with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                        DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY).readValue(text.text());
            } else {
                throw invalid();
            }
            if (payload == null || !payload.isObject() || payload.has("error") || payload.has("resultText"))
                throw invalid();
            if (DRAFT.equals(tool)) validateDraft(payload);
            else if (RECEIPT.equals(tool)) validateReceipt(payload, arguments);
            else throw invalid();
            Map<String, Object> fields = json.convertValue(payload, new TypeReference<>() { });
            return new AgentMcpCallResult(server, tool, json.writeValueAsString(payload), fields);
        } catch (java.io.IOException | IllegalArgumentException failure) {
            throw invalid();
        }
    }

    private static void validateDraft(JsonNode payload) {
        JsonNode contents = payload.path("contents");
        if (payload.size() != 1 || !contents.isArray() || contents.isEmpty()) throw invalid();
        var ids = new java.util.HashSet<Long>();
        for (JsonNode row : contents) {
            JsonNode id = row.path("contentId");
            if (!row.isObject() || row.size() != 3 || !positive(id) || !ids.add(id.longValue())
                    || !nonBlank(row, "platform") || !"DRAFT".equals(row.path("status").textValue())) throw invalid();
        }
    }

    private static void validateReceipt(JsonNode payload, Map<String, Object> arguments) {
        if (arguments == null || !(arguments.get("receiptId") instanceof String expected) || expected.isBlank()
                || !expected.equals(payload.path("receiptId").textValue()) || !nonBlank(payload,"planId")
                || !nonBlank(payload,"requestId") || !nonBlank(payload,"status")
                || !timestamp(payload.path("createdAt")) || !mode(payload)) throw invalid();
        JsonNode attempts = payload.path("attempts");
        if (!attempts.isArray() || attempts.isEmpty()) throw invalid();
        var ids = new java.util.HashSet<String>();
        for (JsonNode row : attempts) {
            JsonNode index = row.path("targetIndex");
            if (!row.isObject() || !nonBlank(row,"attemptId") || !ids.add(row.path("attemptId").textValue())
                    || !index.isIntegralNumber() || !index.canConvertToInt() || index.intValue() < 0
                    || !positive(row.path("accountId")) || !nonBlank(row,"platform")
                    || !nonBlank(row,"status") || !timestamp(row.path("updatedAt")) || !mode(row)) throw invalid();
        }
    }

    private static boolean positive(JsonNode n) { return n.isIntegralNumber() && n.canConvertToLong() && n.longValue() > 0; }
    private static boolean nonBlank(JsonNode n, String field) {
        return n.path(field).isTextual() && !n.path(field).textValue().isBlank();
    }
    private static boolean mode(JsonNode n) {
        return nonBlank(n, "dataMode") && java.util.Arrays.stream(CampaignDataMode.values())
                .anyMatch(m -> m.name().equals(n.path("dataMode").textValue()));
    }
    private static boolean timestamp(JsonNode value) {
        try {
            if (value.isTextual()) return LocalDateTime.parse(value.textValue()) != null;
            // Spring AI 的固定工具序列化器也可按年月日时分秒数组输出 LocalDateTime。
            if (!value.isArray() || value.size() < 5 || value.size() > 7) return false;
            for (JsonNode component : value)
                if (!component.isIntegralNumber() || !component.canConvertToInt()) return false;
            return LocalDateTime.of(value.get(0).intValue(), value.get(1).intValue(), value.get(2).intValue(),
                    value.get(3).intValue(), value.get(4).intValue(), value.path(5).asInt(), value.path(6).asInt()) != null;
        } catch (java.time.DateTimeException invalid) {
            return false;
        }
    }

    private static IllegalStateException invalid() { return new IllegalStateException("MARKETING_MCP_INVALID_RESULT"); }
}
