package com.bkanent.common.a2a.workflow;

import com.fasterxml.jackson.databind.JsonNode;
import com.networknt.schema.JsonSchema;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Validates the business envelope in an official A2A DataPart against its <em>trusted</em> dispatch
 * binding. Pass the agent, action and version from routing/checkpoint state, never from the peer.
 * No method authenticates a sender, authorizes an action, checks a lease, prevents replay or proves
 * that business facts are current. A well-formed RESULT is not necessarily a business success.
 * Instances may be reused. Invalid messages/bindings throw IllegalArgumentException without quoting payloads.
 */
public final class WorkflowContractRegistry {

    public static final String SUPERVISED_ENVELOPE_SCHEMA_ID = WorkflowSchemas.ENVELOPE;
    public static final String COMPARISON_EXTENSION = "urn:bkanent:a2a:recommendation-comparison:publication:1.0";
    private static final String SUPERVISOR = "supervisor";
    private static final String VERSION = "1.0";
    public static final String PUBLICATION_CONTRACT_VERSION = "2.0";
    public static final String PUBLICATION_APPLICATION_ACTION = "marketing.publication.apply-v2";

    /** 仅现有发布申请可走 2.0；未知版本交原 1.0 校验拒绝，不能作为可选版本回退。 */
    public static String supervisedVersion(String agent, String action, JsonNode wire) {
        return "marketing-agent".equals(agent) && PUBLICATION_APPLICATION_ACTION.equals(action)
                && PUBLICATION_CONTRACT_VERSION.equals(wire.path("contractVersion").textValue())
                ? PUBLICATION_CONTRACT_VERSION : VERSION;
    }
    // This route is specified by the supervised workflow, not by arbitrary peer-supplied agent IDs.
    public static final String CUSTOMER_MATCH_ACTION = "customer.listings.match";
    public static final String CUSTOMER_FINALIZE_ACTION = "customer.demand.finalize";
    private static final Key CUSTOMER_FINALIZE = new Key("customer-agent",CUSTOMER_FINALIZE_ACTION,VERSION);
    private static final Key CUSTOMER_MATCH = new Key("customer-agent", CUSTOMER_MATCH_ACTION, VERSION);
    private static final Key DRAFT = new Key("marketing-agent", "marketing.draft.create", VERSION);
    private static final Key SAVE_DRAFT = new Key("marketing-agent", "marketing.draft.save", VERSION);
    private static final Key SUBMIT_DRAFT = new Key("marketing-agent", "marketing.draft.submit", VERSION);
    private static final Key SUBMIT_IMAGE_DRAFT = new Key("marketing-agent", "marketing.draft.submit-with-images", VERSION);
    private static final Key SUBMIT_LICENSED_IMAGE_DRAFT =
            new Key("marketing-agent", "marketing.draft.submit-with-licensed-images", VERSION);
    private static final Key SNAPSHOT = new Key("listing-agent", "listing.snapshot.read", VERSION);
    private static final Key PUBLICATION_APPLICATION = new Key("marketing-agent", PUBLICATION_APPLICATION_ACTION, VERSION);
    private static final Key PUBLICATION_APPLICATION_2 = new Key("marketing-agent", PUBLICATION_APPLICATION_ACTION, PUBLICATION_CONTRACT_VERSION);
    private static final Key TRADE_SOURCE = new Key("listing-agent", "listing.marketing.trade-source.check", VERSION);
    private static final Key CASE_ALTERNATIVES = new Key("listing-agent", "listing.marketing.case-alternatives.read", VERSION);
    private static final Key TRADE_DRAFT_SOURCE = new Key("marketing-agent", "marketing.trade-draft.source.read", VERSION);
    private static final Key TRADE_PENDING_REVIEW = new Key("marketing-agent", "marketing.trade-draft.pending-review.read", VERSION);
    private static final Key TRADE_PENDING_IMAGE = new Key("marketing-agent", "marketing.trade-draft.pending-image-review.read", VERSION);
    private static final Key SALE_SHOWCASE_CREATE = new Key("marketing-agent", "marketing.trade-draft.sale-showcase.create", VERSION);
    private static final Key TRADE_CONVERSION_IMAGE_SUBMIT = new Key("marketing-agent", "marketing.trade-draft.sale-conversion.submit-image", VERSION);
    private static final Key TRADE_CONVERSION_GROUP_SUBMIT = new Key("marketing-agent", "marketing.trade-draft.sale-conversion.submit-image-group", VERSION);
    private static final Key TRADE_CONVERSION_GROUP_DECIDE = new Key("marketing-agent", "marketing.trade-draft.sale-conversion.decide-image-group", VERSION);
    private static final Key TRADE_IMAGE_CONFIRM = new Key("marketing-agent", "marketing.trade-draft.sale-conversion.confirm-image", VERSION);
    private static final Key TRADE_IMAGE_RETURN = new Key("marketing-agent", "marketing.trade-draft.sale-conversion.return-image", VERSION);
    private static final Key TRADE_CONVERSION_DECIDE = new Key("marketing-agent", "marketing.trade-draft.sale-conversion.decide", VERSION);
    private static final Key TRADE_CONVERSION_SUBMIT = new Key("marketing-agent", "marketing.trade-draft.sale-conversion.submit", VERSION);
    private static final Key TRADE_SALE_PENDING = new Key("marketing-agent", "marketing.trade-draft.sale-conversions.read-with-pending", VERSION);
    private static final Key TRADE_SALE_GROUP_PENDING = new Key("marketing-agent", "marketing.trade-draft.sale-conversions.read-with-group-pending", VERSION);
    private static final Key TRADE_SALE_CONVERSIONS = new Key("marketing-agent", "marketing.trade-draft.sale-conversions.read", VERSION);
    private static final Map<Key, Key> DEPENDENCIES = Map.of(DRAFT, SNAPSHOT, SAVE_DRAFT, SNAPSHOT,
            SUBMIT_DRAFT, SNAPSHOT, SUBMIT_IMAGE_DRAFT, SNAPSHOT, SUBMIT_LICENSED_IMAGE_DRAFT, SNAPSHOT,
            PUBLICATION_APPLICATION, SNAPSHOT, PUBLICATION_APPLICATION_2, SNAPSHOT);

    private final WorkflowSchemas schemas;
    private final JsonNode comparisonCatalog;
    private final JsonSchema envelope;
    private final Map<Key, Action> actions;
    private final Map<Key, String> fingerprints;

    public WorkflowContractRegistry() {
        this(WorkflowSchemas.readResource("a2a-workflow.schema.json"), WorkflowSchemas.readResource("listing-actions.schema.json"),
                WorkflowSchemas.readResource("marketing-actions.schema.json"));
    }

    WorkflowContractRegistry(JsonNode envelopeSchema, JsonNode listingSchema, JsonNode marketingSchema) {
        this(new WorkflowSchemas(envelopeSchema, listingSchema, marketingSchema));
    }

    WorkflowContractRegistry(WorkflowSchemas schemas) {
        this.schemas = schemas;
        comparisonCatalog = schemas.comparisonCatalog();
        envelope = schemas.compile(WorkflowSchemas.ENVELOPE);
        Map<Key, Action> registered = new HashMap<>();
        register(schemas, WorkflowSchemas.LISTING, "listing", registered);
        register(schemas, WorkflowSchemas.MARKETING, "marketing", registered);
        // 只登记客户动作；旧动作仍按自己的契约根计算原指纹。
        register(schemas, WorkflowSchemas.CUSTOMER, "customer", registered);
        register(schemas, WorkflowSchemas.COMPARISON, "listing", registered);
        register(schemas, WorkflowSchemas.CUSTOMER_DEMAND, "customer", registered);
        // 分开登记，绝不改变现有动作注册位置或 1.0 已封存的指纹。
        String newer = WorkflowSchemas.MARKETING + "#/x-actions-v2/" + PUBLICATION_APPLICATION_ACTION;
        if (!PUBLICATION_CONTRACT_VERSION.equals(schemas.at(newer).path("contractVersion").textValue())) {
            throw new IllegalArgumentException("Invalid publication 2.0 registration");
        }
        registered.put(PUBLICATION_APPLICATION_2, new Action(schemas.compile(newer + "/request"),
                schemas.compile(newer + "/result"), Map.of(), List.of(newer)));
        actions = Map.copyOf(registered);
        Map<Key, String> digests = new HashMap<>();
        for (var entry : actions.entrySet()) {
            Key key = entry.getKey();
            List<String> roots = new ArrayList<>(entry.getValue().schemaRoots());
            roots.add(WorkflowSchemas.ENVELOPE);
            Key dependency = DEPENDENCIES.get(key);
            String binding = key.identifier();
            if (dependency != null) {
                roots.addAll(lookup(dependency).schemaRoots());
                binding += " -> " + dependency.identifier();
            }
            digests.put(key, schemas.fingerprint(binding, roots));
        }
        fingerprints = Map.copyOf(digests);
    }

    /** 仅发布动作契约，不表示已经接入业务事实或授予当前用户执行权。 */
    public JsonNode comparisonCatalog() {
        return comparisonCatalog.deepCopy();
    }

    public JsonNode comparisonActionSchema(String action, String direction) {
        if (!isComparisonAction(action) || !("request".equals(direction) || "result".equals(direction)))
            throw new IllegalArgumentException("Unknown comparison schema");
        return schemas.comparisonActionSchema(action, direction);
    }

    public boolean isComparisonAction(String action) {
        return action != null && comparisonCatalog.path("x-actions").has(action);
    }

    /** Lowercase SHA-256 of the bound action's canonical schema graph, including waits and dependency I/O. */
    public String fingerprint(String agentId, String action, String contractVersion) {
        Key key = new Key(agentId, action, contractVersion);
        lookup(key);
        return fingerprints.get(key);
    }

    /** A new Supervisor-to-domain REQUEST only; resumes must use validateResume with the original wait. */
    public void validateRequest(String agentId, String action, String contractVersion, JsonNode request) {
        Key key = new Key(agentId, action, contractVersion);
        Action registered = lookup(key);
        checkEnvelope(key, request, false);
        expect(request, "kind", "REQUEST");
        validate(registered.request(), request.get("payload"), "request payload");
        distinctPair(action, request.path("payload"));
    }

    /**
     * Checks outbound wire shape. A resume's checkpoint, choices and action-specific payload still
     * require {@link #validateResume(String, String, String, JsonNode, JsonNode)} before dispatch.
     */
    public void validateOutbound(String agentId, String action, String contractVersion, JsonNode message) {
        Key key = new Key(agentId, action, contractVersion);
        Action registered = lookup(key);
        checkEnvelope(key, message, false);
        switch (message.path("kind").asText()) {
            case "REQUEST" -> {
                validate(registered.request(), message.get("payload"), "request payload");
                distinctPair(action, message.path("payload"));
            }
            case "RESUME_HUMAN" -> {
                JsonNode payload = message.get("payload");
                validate(registered.human(payload).answer(payload.path("decision").textValue()),
                        payload.get("answers"), "human answers");
            }
            case "RESUME_DOMAIN" -> {
                Key child = DEPENDENCIES.get(key);
                if (child == null) throw new IllegalArgumentException("No dependency registered for this action");
                JsonNode outcome = message.get("payload").get("outcome");
                if ("SUCCEEDED".equals(outcome.path("status").textValue())) {
                    validate(lookup(child).result(), outcome.get("payload"), "dependency result");
                }
            }
            default -> throw new IllegalArgumentException("Unexpected outbound workflow kind");
        }
    }

    /** A domain-to-Supervisor RESULT. Does not prove inReplyTo belongs to an outstanding request. */
    public void validateResponse(String agentId, String action, String contractVersion, JsonNode result) {
        Key key = new Key(agentId, action, contractVersion);
        Action registered = lookup(key);
        checkEnvelope(key, result, true);
        expect(result, "kind", "RESULT");
        JsonNode payload = result.get("payload");
        switch (result.path("status").asText()) {
            case "SUCCEEDED" -> validate(registered.result(), payload, "success payload");
            case "FAILED" -> { /* Failure shape and recovery are closed by the common envelope. */ }
            case "WAITING_HUMAN" -> {
                Human human = registered.human(payload);
                validate(human.view(), payload.get("view"), "human view");
                payload.get("allowedDecisions").forEach(decision -> human.answer(decision.textValue()));
            }
            case "WAITING_DOMAIN" -> validate(dependency(key, payload).request(), payload.get("request"), "dependency request");
            default -> throw new IllegalArgumentException("Unknown workflow result status");
        }
    }

    /** Also matches workflowId and inReplyTo against the trusted, already-validated dispatch or resume. */
    public void validateResponse(String agentId, String action, String contractVersion, JsonNode sentRequestOrResume, JsonNode result) {
        validateResponse(agentId, action, contractVersion, result);
        checkEnvelope(new Key(agentId, action, contractVersion), sentRequestOrResume, false);
        switch (sentRequestOrResume.path("kind").asText()) {
            case "REQUEST", "RESUME_HUMAN", "RESUME_DOMAIN" -> {
                checkReply(sentRequestOrResume, result);
                if (TRADE_SOURCE.equals(new Key(agentId, action, contractVersion))
                        && "SUCCEEDED".equals(result.path("status").textValue())
                        && "AVAILABLE".equals(result.path("payload").path("status").textValue())) {
                    // 事务事实回执不能替换请求原定的房源、用途或版本。
                    var expected = sentRequestOrResume.path("payload");
                    var source = result.path("payload").path("source");
                    match(expected, "listingRef", source, "listingRef");
                    match(expected, "marketingUse", source, "marketingUse");
                    match(expected, "expectedListingVersion", source, "listingVersion");
                    match(expected, "expectedBasisRef", source, "basisRef");
                }
                if (isComparisonAction(action) && "SUCCEEDED".equals(result.path("status").textValue())) {
                    // 成功回执应答原条件或原报告；字段结构正确仍不能串用另一笔业务。
                    comparisonCorrelation(action, sentRequestOrResume.path("payload"), result.path("payload"));
                }
                var responseKey = new Key(agentId, action, contractVersion);
                if(CUSTOMER_FINALIZE.equals(responseKey)){
                    if("SUCCEEDED".equals(result.path("status").textValue())){
                        var expected=sentRequestOrResume.path("payload");var actual=result.path("payload");
                        match(expected,"customerId",actual,"customerId");
                        match(expected,"closureId",actual,"closureId");
                        long base=expected.path("baseDemandVersion").longValue();
                        long version=actual.path("demandVersion").longValue();
                        // 结束回执不能更换买方、结束事件或正式版本，也不把未知写成未变化。
                        if(!actual.path("demandVersion").canConvertToLong()||
                            ("UPDATED".equals(actual.path("outcome").asText())
                                ?base==Long.MAX_VALUE||version!=base+1||!actual.path("previousDemandVersion").canConvertToLong()
                                    ||actual.path("previousDemandVersion").longValue()!=base
                                :version!=base))throw new IllegalArgumentException("Mismatched customer demand closure version");
                    }else if(!"FAILED".equals(result.path("status").textValue()))
                        throw new IllegalArgumentException("Unexpected customer demand closure state");
                }
                if(CUSTOMER_MATCH.equals(responseKey) && "REQUEST".equals(sentRequestOrResume.path("kind").textValue())){
                    var expected=sentRequestOrResume.path("payload");
                    if("SUCCEEDED".equals(result.path("status").textValue())){
                        match(expected,"customerId",result.path("payload"),"customerId");
                        var effective=result.at("/payload/effectiveCriteria");
                        MatchingHardCriteria.requirePreservedInput(expected,effective);
                        MatchingHardCriteria.requireCompletedMatches(effective,result.path("payload"));
                        MatchingSoftPreferences.requireResult(effective,result.path("payload"));
                    }else if("WAITING_HUMAN".equals(result.path("status").textValue())){
                        var wait=result.path("payload");
                        match(expected,"customerId",wait.path("subject"),"resourceId");
                        match(expected,"customerId",wait.path("view"),"customerId");
                        expect(wait.path("subject"),"resourceType","customer-profile");
                        MatchingHardCriteria.requireWait(expected,wait.path("view"));
                    }
                }
                if(CUSTOMER_MATCH.equals(responseKey) && "RESUME_HUMAN".equals(sentRequestOrResume.path("kind").textValue())
                        && "SUCCEEDED".equals(result.path("status").textValue())){
                    var payload=sentRequestOrResume.path("payload");
                    match(payload.path("subject"),"resourceId",result.path("payload"),"customerId");
                    var expected=new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode();
                    expected.set("criteria",payload.at("/answers/criteria"));
                    var effective=result.at("/payload/effectiveCriteria");
                    MatchingHardCriteria.requirePreservedInput(expected,effective);
                    MatchingHardCriteria.requireCompletedMatches(effective,result.path("payload"));
                    MatchingSoftPreferences.requireResult(effective,result.path("payload"));
                }
                if (CASE_ALTERNATIVES.equals(responseKey) && "SUCCEEDED".equals(result.path("status").textValue())
                        && "AVAILABLE".equals(result.at("/payload/status").textValue())) {
                    var requested = sentRequestOrResume.path("payload");
                    var payload = result.path("payload");
                    if (!requested.equals(payload.path("case"))) {
                        throw new IllegalArgumentException("Mismatched case alternative source");
                    }
                    var seen = new java.util.HashSet<JsonNode>();
                    seen.add(requested.path("listingRef"));
                    for (var candidate : payload.path("items")) {
                        if (!seen.add(candidate.path("listingRef"))) {
                            throw new IllegalArgumentException("Original or duplicate case alternative");
                        }
                    }
                }
                if (SALE_SHOWCASE_CREATE.equals(responseKey) && "SUCCEEDED".equals(result.path("status").textValue())) {
                    var expected = sentRequestOrResume.path("payload");
                    var received = result.path("payload").path("command");
                    match(expected, "originalRunId", received, "originalRunId");
                    match(expected, "requestId", received, "requestId");
                    match(expected.path("origin"), "contentId", received.path("origin"), "contentId");
                    match(expected.path("origin"), "contentHash", received.path("origin"), "contentHash");
                    if (expected.path("origin").path("revision").longValue()
                            != received.path("origin").path("revision").longValue()) {
                        throw new IllegalArgumentException("Mismatched sale showcase revision");
                    }
                }
                if ((TRADE_SALE_CONVERSIONS.equals(responseKey) || TRADE_SALE_PENDING.equals(responseKey)
                        || TRADE_SALE_GROUP_PENDING.equals(responseKey))
                        && "SUCCEEDED".equals(result.path("status").textValue())) {
                    var expected = sentRequestOrResume.path("payload");
                    var page = result.path("payload");
                    match(expected.path("origin"), "contentId", page.path("origin"), "contentId");
                    match(expected.path("origin"), "contentHash", page.path("origin"), "contentHash");
                    if (expected.path("origin").path("revision").longValue() != page.path("origin").path("revision").longValue()
                            || expected.path("page").intValue() != page.path("page").intValue()
                            || expected.path("pageSize").intValue() != page.path("pageSize").intValue()
                            || page.path("items").size() > expected.path("pageSize").intValue()) {
                        throw new IllegalArgumentException("Mismatched sale conversion page");
                    }
                    if (TRADE_SALE_PENDING.equals(responseKey) || TRADE_SALE_GROUP_PENDING.equals(responseKey)) {
                        for (JsonNode item : page.path("items")) {
                            var conversion = item.path("conversion");
                            long textCount = 0;
                            long imageCount = 0;
                            for (JsonNode pending : item.path("pendingReviews")) {
                                String kind = pending.path("kind").textValue();
                                if ("TEXT_REVIEW".equals(kind)) {
                                    match(conversion, "tradeReviewId", pending, "reviewId");
                                    textCount++;
                                } else if ("IMAGE_GROUP_DEIDENTIFICATION_REVIEW".equals(kind)) {
                                    // 双图待办必须明确请求，且同一成交稿版不能同时出现其他送审方式。
                                    if (!TRADE_SALE_GROUP_PENDING.equals(responseKey)
                                            || !"COMPLETED_CASE".equals(conversion.path("marketingUse").textValue())
                                            || item.path("pendingReviews").size() != 1) {
                                        throw new IllegalArgumentException("Mismatched current image group review projection");
                                    }
                                    imageCount++;
                                } else imageCount++;
                            }
                            if (textCount != ("PENDING_REVIEW".equals(conversion.path("status").textValue()) ? 1 : 0)
                                    || imageCount > 1) throw new IllegalArgumentException("Mismatched current review projection");
                        }
                    }
                }
                if ((TRADE_CONVERSION_SUBMIT.equals(responseKey) || TRADE_CONVERSION_IMAGE_SUBMIT.equals(responseKey)
                        || TRADE_CONVERSION_DECIDE.equals(responseKey) || TRADE_IMAGE_RETURN.equals(responseKey)
                        || TRADE_IMAGE_CONFIRM.equals(responseKey) || TRADE_CONVERSION_GROUP_SUBMIT.equals(responseKey)
                        || TRADE_CONVERSION_GROUP_DECIDE.equals(responseKey))
                        && "SUCCEEDED".equals(result.path("status").textValue())) {
                    var expected = sentRequestOrResume.path("payload");
                    var received = result.at("/payload/command");
                    match(expected, "originalRunId", received, "originalRunId");
                    match(expected, "requestId", received, "requestId");
                    match(expected.path("origin"), "contentId", received.path("origin"), "contentId");
                    match(expected.path("origin"), "contentHash", received.path("origin"), "contentHash");
                    match(expected.path("draft"), "draftId", received.path("draft"), "draftId");
                    match(expected.path("draft"), "contentDigest", received.path("draft"), "contentDigest");
                    // 同一修订经 JSON 往返可能从 LongNode 转为 IntNode，按已校验的整数值匹配。
                    if (expected.at("/origin/revision").longValue() != received.at("/origin/revision").longValue()
                            || expected.at("/draft/revision").longValue() != received.at("/draft/revision").longValue()) {
                        throw new IllegalArgumentException("Mismatched trade conversion submit revision");
                    }
                    if (TRADE_IMAGE_CONFIRM.equals(responseKey)) {
                        match(expected, "packetId", received, "packetId");
                        match(expected, "previewSha256", received, "previewSha256");
                    }
                    if (TRADE_IMAGE_RETURN.equals(responseKey)) {
                        for (String field : List.of("packetId", "previewSha256", "reason")) {
                            match(expected, field, received, field);
                        }
                    }
                    if (TRADE_CONVERSION_DECIDE.equals(responseKey)) {
                        match(expected, "reviewId", received, "reviewId");
                        match(expected, "decision", received, "decision");
                        if (!java.util.Objects.equals(expected.get("reason"), received.get("reason"))) {
                            throw new IllegalArgumentException("Mismatched trade conversion return reason");
                        }
                    }
                    if (TRADE_CONVERSION_GROUP_DECIDE.equals(responseKey)) {
                        // 顺序也是审核对象；回复不能换组、换顺序、换决定或替换理由。
                        for (String field : List.of("group", "confirmDecision", "decision", "reason", "humanReviewedDeidentification")) {
                            match(expected, field, received, field);
                        }
                    }
                    if (TRADE_CONVERSION_GROUP_SUBMIT.equals(responseKey)) {
                        match(expected, "confirmSubmit", received, "confirmSubmit");
                        match(expected.path("group"), "groupId", received.path("group"), "groupId");
                        match(expected.path("group"), "groupHash", received.path("group"), "groupHash");
                    }
                    if (TRADE_CONVERSION_IMAGE_SUBMIT.equals(responseKey)) {
                        var image = expected.path("image");
                        var echoed = received.path("image");
                        for (String field : List.of("candidateId", "imageUuid", "imageHash", "previewSha256")) {
                            match(image, field, echoed, field);
                        }
                        if (image.path("imageVersion").longValue() != echoed.path("imageVersion").longValue()) {
                            throw new IllegalArgumentException("Mismatched trade conversion image version");
                        }
                    }
                }
                if ((TRADE_DRAFT_SOURCE.equals(responseKey) || TRADE_PENDING_REVIEW.equals(responseKey)
                        || TRADE_PENDING_IMAGE.equals(responseKey))
                        && "SUCCEEDED".equals(result.path("status").textValue())) {
                    var expected = sentRequestOrResume.path("payload");
                    var draft = result.path("payload").path("draft");
                    match(expected, "draftId", draft, "draftId");
                    match(expected, "contentDigest", draft, "contentDigest");
                    if (!expected.path("revision").isIntegralNumber() || !expected.path("revision").canConvertToLong()
                            || expected.path("revision").longValue() != draft.path("revision").longValue()) {
                        throw new IllegalArgumentException("Mismatched trade draft revision");
                    }
                    if (TRADE_PENDING_IMAGE.equals(responseKey) && result.path("payload").has("packetId")) {
                        match(expected, "packetId", result.path("payload"), "packetId");
                    }
                }
            }
            default -> throw new IllegalArgumentException("Result must answer a dispatch or resume");
        }
    }

    /**
     * Checks a Supervisor-to-domain resume against a trusted waiting RESULT read from the checkpoint.
     * For human decisions it matches the challenge, human action, complete subject (including revision),
     * offered option and that option's answers schema. For domain decisions it matches the dependency ID
     * and selects the nested outcome schema from the wait, not the incoming resume. The caller must
     * independently match the official Task, approvalId, decisionId, child outcome message and contents
     * to durable records, reauthorize, and atomically consume the still-open checkpoint.
     */
    public void validateResume(String agentId, String action, String contractVersion, JsonNode waitingResult, JsonNode resume) {
        Key key = new Key(agentId, action, contractVersion);
        validateResponse(agentId, action, contractVersion, waitingResult);
        checkEnvelope(key, resume, false);
        checkReply(waitingResult, resume);
        JsonNode waiting = waitingResult.get("payload");
        JsonNode decision = resume.get("payload");
        switch (waitingResult.path("status").asText()) {
            case "WAITING_HUMAN" -> {
                expect(resume, "kind", "RESUME_HUMAN");
                match(waiting, "challengeId", decision, "challengeId");
                match(waiting, "humanAction", decision, "humanAction");
                match(waiting, "subject", decision, "subject");
                JsonNode choice = decision.get("decision");
                boolean offered = false;
                for (JsonNode option : waiting.get("allowedDecisions")) {
                    offered |= option.equals(choice);
                }
                if (!offered) {
                    throw new IllegalArgumentException("Decision was not offered by this wait");
                }
                validate(lookup(key).human(waiting).answer(choice.textValue()), decision.get("answers"), "human answers");
            }
            case "WAITING_DOMAIN" -> {
                expect(resume, "kind", "RESUME_DOMAIN");
                match(waiting, "dependencyId", decision, "dependencyId");
                JsonNode outcome = decision.get("outcome");
                if ("SUCCEEDED".equals(outcome.get("status").textValue())) {
                    validate(dependency(key, waiting).result(), outcome.get("payload"), "dependency result");
                } // The other branch is FAILED, whose payload was already checked by the envelope.
            }
            default -> throw new IllegalArgumentException("A terminal result cannot be resumed");
        }
    }

    private static void distinctPair(String action, JsonNode input) {
        // 同一房源的两个版本不是两套房。
        if ("listing.comparison.create-pair".equals(action) && input.at("/selection/0/listingRef").equals(input.at("/selection/1/listingRef")))
            throw new IllegalArgumentException("Duplicate comparison listing");
    }

    private static void comparisonCorrelation(String action, JsonNode input, JsonNode output) {
        var report = output.path("report");
        switch (action) {
            case "listing.recommendation.prepare" -> match(input,"criteria",output,"criteria");
            case "listing.comparison.read" -> {
                match(input,"reportId",output,"reportId");
                if(output.has("rows"))comparisonRows(output);
            }
            case "listing.comparison.create-pair" -> {
                match(input,"criteria",report,"criteria");
                if (report.has("recommendationRef")) match(input,"recommendationRef",report,"recommendationRef");
                for (var selected : input.path("selection")) {
                    boolean found = false;
                    for (var card : report.path("cards"))
                        if (selected.path("listingRef").equals(card.path("listingRef"))
                                && selected.path("expectedRevision").equals(card.path("revision"))) found = true;
                    if (!found) throw new IllegalArgumentException("Mismatched selected listing");
                }
                // 新领域结果携带原报告行。存量视图允许无 rows；提供时必须与原卡片同身份、同事实。
                if (report.has("rows")) comparisonRows(report);
            }
            case "listing.comparison.regenerate" -> {
                if ("REGENERATED".equals(output.path("outcome").asText())) {
                    match(input,"reportId",report,"previousReportId");
                    match(input,"criteria",report,"criteria");
                    if (input.path("reportId").equals(report.path("reportId")))
                        throw new IllegalArgumentException("Regeneration cannot replace the previous report");
                    if(report.has("rows"))comparisonRows(report);
                } else match(input,"reportId",output,"reportId");
            }
            default -> throw new IllegalArgumentException("Unknown comparison action");
        }
    }

    private static void comparisonRows(JsonNode report) {
        var rows=report.path("rows");var cards=report.path("cards");
        if(rows.size()!=cards.size()) throw new IllegalArgumentException("Mismatched comparison rows");
        for(int i=0;i<cards.size();i++){
            var card=cards.get(i);var row=rows.get(i);var values=row.path("values");
            if(!card.path("listingRef").equals(row.path("listingRef"))) throw new IllegalArgumentException("Mismatched comparison row source");
            var money=card.path("totalPrice");
            String price="CNY".equals(money.path("currency").asText())&&"YUAN".equals(money.path("unit").asText())
                ? comparisonText(money.path("amount")):"未知";
            if(!price.equals(values.path("totalPriceCny").asText())
                    ||!comparisonText(card.path("areaSquareMetres")).equals(values.path("areaSquareMetres").asText())
                    ||!comparisonText(card.path("unitPriceCnyPerSquareMetre")).equals(values.path("unitPriceCnyPerSquareMetre").asText())
                    ||!comparisonText(card.path("title")).equals(row.path("title").asText()))
                throw new IllegalArgumentException("Mismatched comparison row fact");
            for(String key:java.util.List.of("layout","floorLevel","decoration","schoolZone","traffic","verificationStatus","status"))
                if(!card.path("attributes").path(key).asText("未知").equals(values.path(key).asText()))
                    throw new IllegalArgumentException("Mismatched comparison row attribute");
        }
    }

    private static String comparisonText(JsonNode fact) {
        String text=fact.textValue();
        return text==null||text.isBlank()?"未知":text;
    }

    private void checkEnvelope(Key key, JsonNode message, boolean response) {
        validate(envelope, message, "workflow envelope");
        expect(message, "action", key.action());
        expect(message, "contractVersion", key.version());
        expect(message, "sourceAgent", response ? key.agent() : SUPERVISOR);
        expect(message, "targetAgent", response ? SUPERVISOR : key.agent());
    }

    private static void checkReply(JsonNode sent, JsonNode reply) {
        match(sent, "workflowId", reply, "workflowId");
        match(sent, "messageId", reply, "inReplyTo");
    }

    private static void match(JsonNode original, String field, JsonNode reply, String replyField) {
        if (!original.path(field).equals(reply.path(replyField))) {
            throw new IllegalArgumentException("Mismatched workflow correlation: " + replyField);
        }
    }

    private static void expect(JsonNode object, String field, String expected) {
        if (!expected.equals(object.path(field).textValue())) {
            throw new IllegalArgumentException("Unexpected workflow field: " + field);
        }
    }

    private static void validate(JsonSchema schema, JsonNode value, String boundary) {
        if (value == null || !schema.validate(value).isEmpty()) {
            // Full validator messages can include instance data; never echo them across this boundary.
            throw new IllegalArgumentException("Invalid " + boundary);
        }
    }

    private Action lookup(Key key) {
        Action action = actions.get(key);
        if (action == null) {
            throw new IllegalArgumentException("Unregistered workflow action binding");
        }
        return action;
    }

    private Action dependency(Key parent, JsonNode waiting) {
        Key child = new Key(waiting.path("targetAgent").textValue(), waiting.path("action").textValue(),
                waiting.path("contractVersion").textValue());
        if (!child.equals(DEPENDENCIES.get(parent))) {
            throw new IllegalArgumentException("Dependency is not registered for this action");
        }
        return lookup(child);
    }

    private static void register(WorkflowSchemas schemas, String document, String domain, Map<Key, Action> registered) {
        JsonNode entries = schemas.at(document + "#/x-actions");
        if (!entries.isObject() || entries.isEmpty()) {
            throw new IllegalArgumentException("Missing workflow action catalog");
        }
        entries.fields().forEachRemaining(entry -> {
            String name = entry.getKey();
            JsonNode spec = entry.getValue();
            if (!name.startsWith(domain + ".") || !name.matches("[a-z][a-z0-9-]*(\\.[a-z][a-z0-9-]*)+")
                    || !VERSION.equals(spec.path("contractVersion").textValue())) {
                throw new IllegalArgumentException("Invalid workflow action registration");
            }
            String root = document + "#/x-actions/" + name;
            List<String> roots = new ArrayList<>(List.of(root));
            Map<String, Human> humans = new HashMap<>();
            JsonNode viewOverrides = spec.path("waitingHumanViewOverrides");
            if (!viewOverrides.isMissingNode() && !viewOverrides.isObject()) {
                throw new IllegalArgumentException("Expected an object of human view overrides");
            }
            if (spec.has("waitingHumanActionIds")) {
                if (!spec.get("waitingHumanActionIds").isArray()) {
                    throw new IllegalArgumentException("Expected a list of human action IDs");
                }
                for (JsonNode id : spec.get("waitingHumanActionIds")) {
                    String humanRoot = document + "#/x-humanActions/" + id.asText();
                    roots.add(humanRoot);
                    String view = viewOverrides.has(id.asText())
                            ? root + "/waitingHumanViewOverrides/" + id.asText() : humanRoot + "/view";
                    humans.put(id.asText(), humanRegistration(schemas, humanRoot, view));
                }
            }
            viewOverrides.fieldNames().forEachRemaining(id -> {
                if (!humans.containsKey(id)) throw new IllegalArgumentException("View override requires a registered human action");
            });
            Key key = new Key(domain + "-agent", name, VERSION);
            Action binding = new Action(schemas.compile(root + "/request"), schemas.compile(root + "/result"),
                    Map.copyOf(humans), List.copyOf(roots));
            // 不允许另一份文档静默覆盖同一领域、动作及版本。
            if (registered.putIfAbsent(key, binding) != null) throw new IllegalArgumentException("Duplicate workflow action");
        });
    }

    private static Human humanRegistration(WorkflowSchemas schemas, String root, String view) {
        Map<String, JsonSchema> answers = new HashMap<>();
        String prefix = root + "/answersByDecision";
        schemas.at(prefix).fieldNames().forEachRemaining(name -> answers.put(name, schemas.compile(prefix + "/" + name)));
        if (answers.isEmpty()) {
            throw new IllegalArgumentException("Expected registered human decision answers");
        }
        return new Human(schemas.compile(view), Map.copyOf(answers));
    }

    private record Key(String agent, String action, String version) {
        private String identifier() {
            return agent + "/" + action + "/" + version;
        }
    }

    private record Action(JsonSchema request, JsonSchema result, Map<String, Human> humans, List<String> schemaRoots) {
        private Human human(JsonNode payload) {
            Human human = humans.get(payload.path("humanAction").asText());
            if (human == null) {
                throw new IllegalArgumentException("Human work is not registered for this action");
            }
            return human;
        }
    }

    private record Human(JsonSchema view, Map<String, JsonSchema> answers) {
        private JsonSchema answer(String decision) {
            JsonSchema schema = answers.get(decision);
            if (schema == null) {
                throw new IllegalArgumentException("Decision is not registered for this human action");
            }
            return schema;
        }
    }
}
