package com.bkanent.agent.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.Set;

/** Closed JSON shapes at the HTTP boundary; the workflow still checks persisted subjects and decisions. */
final class SupervisedDraftHttp {
    private static final Set<String> ENVELOPE = Set.of("sessionId", "requestId", "type");

    private SupervisedDraftHttp() { }

    record Command(String sessionId, String requestId, Type type, ObjectNode input) {
        boolean startsRun() { return type == Type.SAVE && !input.has("expectedDraft"); }
    }

    enum Type { SAVE, SUBMIT, SUBMIT_WITH_IMAGES, SUBMIT_WITH_LICENSED_IMAGES, REFRESH_IMAGES, REPLACE_IMAGES, APPLY_PUBLICATION, DECIDE, RECOVER }

    static JsonNode runView(JsonNode run) {
        return project(run, "runId", "sessionId", "status", "draft", "failure", "approvalId", "recoveryRequestId", "publicationApplication");
    }

    static JsonNode recentRun(JsonNode run) {
        return project(run, "runId", "status", "updatedAt", "title", "revision");
    }

    static JsonNode approvalSummary(JsonNode approval) {
        return project(approval, "approvalId", "runId", "sessionId", "humanAction", "expiresAt");
    }

    static JsonNode approvalView(JsonNode approval) {
        return project(approval, "approvalId", "runId", "sessionId", "humanAction", "expiresAt",
                "subject", "view", "allowedDecisions");
    }

    private static ObjectNode project(JsonNode source, String... fields) {
        if (source == null || !source.isObject()) throw new IllegalStateException("DRAFT_STATE_INVALID");
        ObjectNode view = JsonNodeFactory.instance.objectNode();
        for (String field : fields) {
            if (source.hasNonNull(field)) view.set(field, source.get(field));
        }
        return view;
    }

    static Command command(JsonNode body) {
        if (body == null || !body.isObject()) throw invalid();
        String sessionId = id(body.path("sessionId").textValue());
        String requestId = id(body.path("requestId").textValue());
        String typeValue = body.path("type").textValue();
        if (typeValue == null) throw invalid();
        Type type = Type.valueOf(typeValue);
        Set<String> fields = switch (type) {
            case SAVE -> Set.of("listingRef", "title", "body", "generatedDraft", "expectedDraft", "clearImages", "bodyAuthority");
            case SUBMIT, SUBMIT_WITH_IMAGES -> Set.of("draft", "selectedAssets");
            case SUBMIT_WITH_LICENSED_IMAGES -> Set.of("draft", "selectedAssets", "publicationTarget");
            case REFRESH_IMAGES -> Set.of("draft", "reopenForReview");
            case REPLACE_IMAGES -> Set.of("draft", "replacementAssets");
            case APPLY_PUBLICATION -> Set.of("draft", "channel", "targetRef");
            case DECIDE -> Set.of("approvalId", "subject", "decision", "answers");
            case RECOVER -> Set.of();
        };
        fieldNames(body, fields, ENVELOPE);
        switch (type) {
            case SAVE -> {
                listing(body.path("listingRef"));
                text(body.path("title"), 200);
                if (body.has("generatedDraft")) {
                    // 生成结果只可作为新稿输入；禁止同时传手填正文或借它覆盖已有修订。
                    if (body.has("body") || body.has("expectedDraft") || body.has("clearImages") || body.has("bodyAuthority")) throw invalid();
                    var source = body.path("generatedDraft");
                    fieldNames(source, Set.of("taskId", "artifactId", "version"), Set.of());
                    id(source.path("taskId").textValue());
                    id(source.path("artifactId").textValue());
                    var version = source.path("version");
                    if (!version.isIntegralNumber() || !version.canConvertToInt() || version.intValue() < 1) throw invalid();
                } else {
                    text(body.path("body"), 10_000);
                    if (body.has("bodyAuthority")) {
                        var declaration = body.path("bodyAuthority");
                        var kind = declaration.path("kind").textValue();
                        if ("OWN_WRITTEN".equals(kind)) fieldNames(declaration, Set.of("kind"), Set.of());
                        else if ("LICENSED".equals(kind)) {
                            fieldNames(declaration, Set.of("kind","bodyWorkUuid","grantId","bodyVersion"), Set.of());
                            for (var key : Set.of("bodyWorkUuid","grantId")) {
                                var value = declaration.path(key).textValue();
                                if (value == null || !java.util.UUID.fromString(value).toString().equals(value)) throw invalid();
                            }
                            var edition = declaration.path("bodyVersion");
                            if (!edition.isIntegralNumber() || !edition.canConvertToLong() || edition.longValue() != 1) throw invalid();
                        } else throw invalid();
                    }
                }
                if (body.has("expectedDraft")) ref(body.path("expectedDraft"));
                if (body.has("clearImages") && (!body.has("expectedDraft")
                        || !body.path("clearImages").isBoolean() || !body.path("clearImages").booleanValue())) throw invalid();
            }
            case SUBMIT -> {
                ref(body.path("draft"));
                JsonNode assets = body.path("selectedAssets");
                if (!assets.isArray() || !assets.isEmpty()) throw invalid();
            }
            case SUBMIT_WITH_IMAGES, SUBMIT_WITH_LICENSED_IMAGES -> {
                ref(body.path("draft"));
                imageRefs(body.path("selectedAssets"));
                if (type == Type.SUBMIT_WITH_LICENSED_IMAGES) publicationTarget(body.path("publicationTarget"));
            }
            case REFRESH_IMAGES, REPLACE_IMAGES -> {
                JsonNode draft = body.path("draft");
                ref(draft);
                if (!draft.path("revision").canConvertToLong()) throw invalid();
                if (type == Type.REPLACE_IMAGES) imageRefs(body.path("replacementAssets"));
                if (body.has("reopenForReview") && (!body.path("reopenForReview").isBoolean()
                        || !body.path("reopenForReview").booleanValue())) throw invalid();
            }
            case APPLY_PUBLICATION -> {
                ref(body.path("draft"));
                var target = body.path("targetRef").textValue();
                if (!"XIAOHONGSHU".equals(body.path("channel").textValue()) || target == null
                        || !java.util.UUID.fromString(target).toString().equals(target)) throw invalid();
            }
            case DECIDE -> decision(body);
            case RECOVER -> { }
        }
        ObjectNode input = JsonNodeFactory.instance.objectNode().put("type", type.name());
        fields.forEach(field -> {
            if (body.has(field)) input.set(field, body.get(field));
        });
        return new Command(sessionId, requestId, type, input);
    }

    private static void imageRefs(JsonNode images) {
        if (!images.isArray() || images.isEmpty() || images.size() > 9) throw invalid();
        Set<String> seen = new java.util.HashSet<>();
        for (JsonNode image : images) {
            fieldNames(image, Set.of("assetId", "version", "contentHash"), Set.of());
            var assetId = image.path("assetId").textValue();
            var version = image.path("version");
            var hash = image.path("contentHash").textValue();
            if (assetId == null || assetId.length() != 36 || !java.util.UUID.fromString(assetId).toString().equals(assetId)
                    || !seen.add(assetId) || !version.isIntegralNumber() || !version.canConvertToLong() || version.longValue() < 1
                    || hash == null || !hash.matches("[a-f0-9]{64}")) throw invalid();
        }
    }

    private static void publicationTarget(JsonNode target) {
        fieldNames(target, Set.of("accountId", "bindingVersion"), Set.of());
        var accountId = target.path("accountId").textValue();
        var version = target.path("bindingVersion");
        if (accountId == null || !accountId.matches("[1-9][0-9]{0,18}") || Long.parseLong(accountId) < 1
                || !version.isIntegralNumber() || !version.canConvertToLong() || version.longValue() < 1) throw invalid();
    }

    private static void decision(JsonNode body) {
        id(body.path("approvalId").textValue());
        JsonNode subject = body.path("subject");
        fieldNames(subject, Set.of("resourceType", "resourceId", "revision"), Set.of());
        for (String field : Set.of("resourceType", "resourceId", "revision")) text(subject.path(field), 255);
        String decision = body.path("decision").textValue();
        if (decision == null) throw invalid();
        JsonNode answers = body.path("answers");
        switch (decision) {
            case "APPROVE", "KEEP_DRAFT_PRICE" -> fieldNames(answers, Set.of(), Set.of());
            case "RETURN_FOR_CHANGES" -> {
                fieldNames(answers, Set.of("reason"), Set.of());
                text(answers.path("reason"), Integer.MAX_VALUE);
            }
            case "UPDATE_DRAFT_PRICE" -> {
                fieldNames(answers, Set.of("title", "body"), Set.of());
                text(answers.path("title"), 200);
                text(answers.path("body"), 10_000);
            }
            default -> throw invalid();
        }
    }

    private static void listing(JsonNode value) {
        fieldNames(value, Set.of("sourceSystem", "sourceId"), Set.of());
        String sourceId = value.path("sourceId").textValue();
        if (!"legacy-local".equals(value.path("sourceSystem").textValue()) || sourceId == null
                || !sourceId.matches("[1-9][0-9]{0,18}")) throw invalid();
        Long.parseLong(sourceId);
    }

    private static void ref(JsonNode value) {
        fieldNames(value, Set.of("contentId", "revision", "contentHash"), Set.of());
        id(value.path("contentId").textValue());
        JsonNode revision = value.path("revision");
        String hash = value.path("contentHash").textValue();
        if (!revision.isIntegralNumber() || revision.bigIntegerValue().signum() < 1
                || hash == null || !hash.matches("[a-f0-9]{64}")) throw invalid();
    }

    private static void fieldNames(JsonNode node, Set<String> fields, Set<String> envelope) {
        if (!node.isObject()) throw invalid();
        node.fieldNames().forEachRemaining(name -> {
            if (!fields.contains(name) && !envelope.contains(name)) throw invalid();
        });
    }

    private static void text(JsonNode node, int maximum) {
        String text = node.textValue();
        if (text == null || text.isBlank() || text.codePointCount(0, text.length()) > maximum) throw invalid();
    }

    static String id(String value) {
        if (value == null || !value.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")) throw invalid();
        return value;
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("INVALID_DRAFT_COMMAND");
    }
}
