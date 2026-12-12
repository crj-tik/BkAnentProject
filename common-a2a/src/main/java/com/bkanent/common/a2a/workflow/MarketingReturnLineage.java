package com.bkanent.common.a2a.workflow;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.TreeMap;

/** 普通在售稿退回的原请求证据，不附审核意见、正文、会话或任何可重放载荷。 */
public final class MarketingReturnLineage {
    public static final String ACTION = "marketing.draft.submit";

    private MarketingReturnLineage() { }

    public record Pending(MarketingSaveLineage.Origin origin, String decision, String waitMessage, String approval,
                          String requestHash, String content, long revision, String contentHash) {
        public Pending {
            if (origin == null || !id(decision) || !id(waitMessage) || !id(approval) || !hash(requestHash)) {
                throw new IllegalArgumentException("原审核命令证据不完整");
            }
            new MarketingSaveLineage.Saved(decision, decision, content, revision, contentHash);
        }
    }

    public static Pending pending(MarketingSaveLineage.Origin origin, JsonNode request, JsonNode draftRef) {
        var subject = request.at("/payload/subject");
        var decision = request.path("messageId").textValue();
        if (!"RESUME_HUMAN".equals(request.path("kind").textValue())
                || !ACTION.equals(request.path("action").textValue())
                || !"supervisor".equals(request.path("sourceAgent").textValue())
                || !"marketing-agent".equals(request.path("targetAgent").textValue())
                || !origin.run().equals(request.path("workflowId").textValue())
                || !origin.rootMessage().equals(request.at("/payload/agentTaskId").textValue())
                || decision == null || !decision.equals(request.at("/payload/decisionId").textValue())
                || !"marketing.review-draft".equals(request.at("/payload/humanAction").textValue())
                || !"RETURN_FOR_CHANGES".equals(request.at("/payload/decision").textValue())
                || !"marketing-draft".equals(subject.path("resourceType").textValue())
                || !subject.path("resourceId").equals(draftRef.path("contentId"))
                || !subject.path("revision").asText().equals(draftRef.path("revision").asText())
                || !draftRef.path("revision").isIntegralNumber() || !draftRef.path("revision").canConvertToLong()) {
            throw new IllegalArgumentException("不是确切原稿版的退回决定");
        }
        return new Pending(origin, decision, request.path("inReplyTo").textValue(),
                request.at("/payload/approvalId").textValue(), requestHash(request), draftRef.path("contentId").textValue(),
                draftRef.path("revision").longValue(), draftRef.path("contentHash").textValue());
    }

    /** 沿用营销受管回执的规范化摘要，旧签名回执不改写。 */
    public static String requestHash(JsonNode request) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(canonical(request).toString().getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }

    private static JsonNode canonical(JsonNode node) {
        if (node.isObject()) {
            var fields = new TreeMap<String, JsonNode>();
            node.fields().forEachRemaining(entry -> fields.put(entry.getKey(), entry.getValue()));
            var sorted = JsonNodeFactory.instance.objectNode();
            fields.forEach((key, value) -> sorted.set(key, canonical(value)));
            return sorted;
        }
        if (node.isArray()) {
            var sorted = JsonNodeFactory.instance.arrayNode();
            node.forEach(value -> sorted.add(canonical(value)));
            return sorted;
        }
        return node;
    }

    private static boolean id(String value) {
        return value != null && value.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}");
    }

    private static boolean hash(String value) {
        return value != null && value.matches("[a-f0-9]{64}");
    }
}
