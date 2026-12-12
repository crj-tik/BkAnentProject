package com.bkanent.common.a2a.workflow;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.TreeMap;

/** 普通在售稿审核决定的原请求证据，不附审核意见、正文、会话或任何可重放载荷。 */
public final class MarketingReturnLineage {
    public static final String ACTION = "marketing.draft.submit";

    private MarketingReturnLineage() { }

    public record Pending(MarketingSaveLineage.Origin origin, String decision, String waitMessage, String approval,
                          String requestHash, String content, long revision, String contentHash,
                          ApprovalContinuation completion, @JsonInclude(JsonInclude.Include.NON_NULL) PriceChoice price) {
        public Pending(MarketingSaveLineage.Origin origin, String decision, String waitMessage, String approval,
                       String requestHash, String content, long revision, String contentHash) {
            this(origin, decision, waitMessage, approval, requestHash, content, revision, contentHash, null, null);
        }
        public Pending(MarketingSaveLineage.Origin origin, String decision, String waitMessage, String approval,
                       String requestHash, String content, long revision, String contentHash, ApprovalContinuation completion) {
            this(origin, decision, waitMessage, approval, requestHash, content, revision, contentHash, completion, null);
        }
        public Pending {
            if (origin == null || !id(decision) || !id(waitMessage) || !id(approval) || !hash(requestHash)) {
                throw new IllegalArgumentException("原审核命令证据不完整");
            }
            new MarketingSaveLineage.Saved(decision, decision, content, revision, contentHash);
            if (price != null && (completion == null || approval.equals(price.originalApproval()))) {
                throw new IllegalArgumentException("保留原价必须同时绑定独立选择和原审批");
            }
            if (completion != null && (completion.message().equals(decision) || completion.waitMessage().equals(waitMessage))) {
                throw new IllegalArgumentException("复核续办不能复用原决定或待审回执");
            }
        }
    }

    public record PriceChoice(String originalApproval, String noticeHash) {
        public PriceChoice {
            if (!id(originalApproval) || !hash(noticeHash)) throw new IllegalArgumentException("调价通知证据不完整");
        }
    }

    public record ApprovalContinuation(String message, String waitMessage, String dependency, String observation, String hash) {
        public ApprovalContinuation {
            if (!id(message) || !id(waitMessage) || !id(dependency) || !id(observation) || !MarketingReturnLineage.hash(hash)) {
                throw new IllegalArgumentException("原通过续办证据不完整");
            }
        }
    }

    public static Pending pending(MarketingSaveLineage.Origin origin, JsonNode request, JsonNode draftRef) {
        return pending(origin, request, draftRef, null, null);
    }

    public static Pending approval(MarketingSaveLineage.Origin origin, JsonNode decision, JsonNode draftRef,
                                   JsonNode waiting, JsonNode resume) {
        return approval(origin, decision, draftRef, waiting, resume, null);
    }

    public static Pending approval(MarketingSaveLineage.Origin origin, JsonNode decision, JsonNode draftRef,
                                   JsonNode waiting, JsonNode resume, PriceChoice price) {
        var message = waiting.path("messageId").textValue();
        var dependency = waiting.at("/payload/dependencyId").textValue();
        if (!"WAITING_DOMAIN".equals(waiting.path("status").textValue()) || !ACTION.equals(waiting.path("action").textValue())
                || !"marketing-agent".equals(waiting.path("sourceAgent").textValue())
                || !origin.run().equals(waiting.path("workflowId").textValue())
                || !decision.path("messageId").equals(waiting.path("inReplyTo"))
                || !"RESUME_DOMAIN".equals(resume.path("kind").textValue()) || !ACTION.equals(resume.path("action").textValue())
                || !"supervisor".equals(resume.path("sourceAgent").textValue())
                || !"marketing-agent".equals(resume.path("targetAgent").textValue())
                || !origin.run().equals(resume.path("workflowId").textValue())
                || message == null || !message.equals(resume.path("inReplyTo").textValue())
                || !origin.rootMessage().equals(resume.at("/payload/agentTaskId").textValue())
                || dependency == null || !dependency.equals(resume.at("/payload/dependencyId").textValue())
                || !"SUCCEEDED".equals(resume.at("/payload/outcome/status").textValue())) {
            throw new IllegalArgumentException("不是原审核通过的确切续办");
        }
        return pending(origin, decision, draftRef, new ApprovalContinuation(resume.path("messageId").textValue(), message,
                dependency, resume.at("/payload/outcome/messageId").textValue(), requestHash(resume)), price);
    }

    private static Pending pending(MarketingSaveLineage.Origin origin, JsonNode request, JsonNode draftRef,
                                   ApprovalContinuation completion, PriceChoice price) {
        var subject = request.at("/payload/subject");
        var decision = request.path("messageId").textValue();
        if (!"RESUME_HUMAN".equals(request.path("kind").textValue())
                || !ACTION.equals(request.path("action").textValue())
                || !"supervisor".equals(request.path("sourceAgent").textValue())
                || !"marketing-agent".equals(request.path("targetAgent").textValue())
                || !origin.run().equals(request.path("workflowId").textValue())
                || !origin.rootMessage().equals(request.at("/payload/agentTaskId").textValue())
                || decision == null || !decision.equals(request.at("/payload/decisionId").textValue())
                || !(price == null ? "marketing.review-draft" : "marketing.resolve-draft-price").equals(request.at("/payload/humanAction").textValue())
                || !(completion == null ? "RETURN_FOR_CHANGES" : price == null ? "APPROVE" : "KEEP_DRAFT_PRICE").equals(request.at("/payload/decision").textValue())
                || !"marketing-draft".equals(subject.path("resourceType").textValue())
                || !subject.path("resourceId").equals(draftRef.path("contentId"))
                || !subject.path("revision").asText().equals(draftRef.path("revision").asText())
                || !draftRef.path("revision").isIntegralNumber() || !draftRef.path("revision").canConvertToLong()) {
            throw new IllegalArgumentException("不是确切原稿版的审核决定");
        }
        return new Pending(origin, decision, request.path("inReplyTo").textValue(),
                request.at("/payload/approvalId").textValue(), requestHash(request), draftRef.path("contentId").textValue(),
                draftRef.path("revision").longValue(), draftRef.path("contentHash").textValue(), completion, price);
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
