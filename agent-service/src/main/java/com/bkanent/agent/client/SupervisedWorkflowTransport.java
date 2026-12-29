package com.bkanent.agent.client;

import com.bkanent.agent.authorization.AgentAuthorizationScope;
import com.bkanent.agent.config.AgentAuthorizationProperties;
import com.bkanent.common.a2a.A2aBeaconAuthentication;
import com.bkanent.common.a2a.A2aTerminalAction;
import com.bkanent.common.a2a.BeaconA2aHttpClient;
import com.bkanent.common.a2a.workflow.WorkflowContractRegistry;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.a2a.client.A2AClient;
import io.a2a.http.JdkA2AHttpClient;
import io.a2a.spec.A2AServerException;
import io.a2a.spec.Artifact;
import io.a2a.spec.DataPart;
import io.a2a.spec.Message;
import io.a2a.spec.MessageSendConfiguration;
import io.a2a.spec.MessageSendParams;
import io.a2a.spec.SendMessageResponse;
import io.a2a.spec.Task;
import io.a2a.spec.TaskState;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/** Blocking official message/send, isolated from Card discovery and the ordinary model client. */
@Component
public class SupervisedWorkflowTransport {
    private static final String VERSION = "1.0";
    private static final String LISTING = "listing-agent";
    private static final String CUSTOMER = "customer-agent";
    private static final String MARKETING = "marketing-agent";
    private static final String WRITE = "marketing.draft.write.own";
    private static final String REVIEW = "marketing.draft.review.own";
    private static final String TRADE_DRAFT_SOURCE = "marketing.trade-draft.source.read";
    private static final String TRADE_PENDING_REVIEW = "marketing.trade-draft.pending-review.read";
    private static final String TRADE_PENDING_IMAGE = "marketing.trade-draft.pending-image-review.read";
    private static final String SALE_SHOWCASE_CREATE = "marketing.trade-draft.sale-showcase.create";
    private static final String TRADE_CONVERSION_IMAGE_SUBMIT = "marketing.trade-draft.sale-conversion.submit-image";
    private static final String TRADE_CONVERSION_GROUP_SUBMIT = "marketing.trade-draft.sale-conversion.submit-image-group";
    private static final String TRADE_CONVERSION_GROUP_DECIDE = "marketing.trade-draft.sale-conversion.decide-image-group";
    private static final String TRADE_IMAGE_CONFIRM = "marketing.trade-draft.sale-conversion.confirm-image";
    private static final String TRADE_IMAGE_RETURN = "marketing.trade-draft.sale-conversion.return-image";
    private static final String TRADE_CONVERSION_DECIDE = "marketing.trade-draft.sale-conversion.decide";
    private static final String TRADE_CONVERSION_SUBMIT = "marketing.trade-draft.sale-conversion.submit";
    private static final String TRADE_SALE_PENDING = "marketing.trade-draft.sale-conversions.read-with-pending";
    private static final String TRADE_SALE_GROUP_PENDING = "marketing.trade-draft.sale-conversions.read-with-group-pending";
    private static final String TRADE_SALE_CONVERSIONS = "marketing.trade-draft.sale-conversions.read";
    private static final String TRADE_LISTING_CHECK = "listing.marketing.trade-source.check";
    private static final String CASE_ALTERNATIVES = "listing.marketing.case-alternatives.read";
    public static final String DRAFT_REFRESH_IMAGES = "marketing.draft.refresh-images";
    public static final String DRAFT_REPLACE_IMAGES = "marketing.draft.replace-images";
    public static final String DRAFT_SUBMIT_LICENSED_IMAGES = "marketing.draft.submit-with-licensed-images";
    public static final String PUBLICATION = "marketing.publish.prepare";
    public static final String PUBLICATION_MARK = "marketing.publish.mark-not-published";
    public static final String PUBLICATION_VERIFY = "marketing.publish.mark-published";
    public static final String PUBLICATION_RESEND = "marketing.publish.republish";
    public static final String PUBLICATION_MANAGE = "marketing.campaign.publish.manage";
    public static final String PUBLICATION_PREPARE = "marketing.campaign.prepare";
    public static final String PUBLICATION_PUBLISH = "marketing.campaign.publish";
    public static final String PUBLICATION_READ = "marketing.campaign.read";
    // KI-321: keep each exchange below the 30-second Auth freshness window and the 60-second claim fence.
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(3);
    private static final Duration RESPONSE_TIMEOUT = Duration.ofSeconds(10);
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}");

    private final ObjectMapper mapper;
    private final AgentAuthorizationProperties authorization;
    private final URI listingUri;
    private final URI marketingUri;
    private final URI customerUri;
    private final ClientFactory clients;
    private final WorkflowContractRegistry contracts = new WorkflowContractRegistry();

    @Autowired
    public SupervisedWorkflowTransport(ObjectMapper mapper, AgentAuthorizationProperties authorization,
            A2aBeaconAuthentication beacon,
            @Value("${agent.supervised-workflow.listing-uri:}") String listingUri,
            @Value("${agent.supervised-workflow.marketing-uri:}") String marketingUri,
            @Value("${agent.supervised-workflow.customer-uri:}") String customerUri) {
        this(mapper, authorization, listingUri, marketingUri,customerUri, officialClients(beacon));
    }

    public SupervisedWorkflowTransport(ObjectMapper mapper, AgentAuthorizationProperties authorization,
            A2aBeaconAuthentication beacon,String listingUri,String marketingUri) {
        this(mapper,authorization,beacon,listingUri,marketingUri,"");
    }

    SupervisedWorkflowTransport(ObjectMapper mapper, AgentAuthorizationProperties authorization,
            String listingUri, String marketingUri, ClientFactory clients) {
        this(mapper,authorization,listingUri,marketingUri,"",clients);
    }

    SupervisedWorkflowTransport(ObjectMapper mapper, AgentAuthorizationProperties authorization,
            String listingUri, String marketingUri,String customerUri, ClientFactory clients) {
        this.mapper = mapper;
        this.authorization = authorization;
        this.listingUri = pinnedUri(listingUri);
        this.marketingUri = pinnedUri(marketingUri);
        this.customerUri = pinnedUri(customerUri);
        this.clients = clients;
    }

    private CustomerMatchDialogueCriteria matchDialogue;
    @Autowired(required=false)
    void bindCustomerMatchDialogue(CustomerMatchDialogueCriteria dialogue){this.matchDialogue=dialogue;}

    /** 匹配只按此次实际有效匹配权限选原委托，非管理员分类/全读或其他动作。 */
    public JsonNode exchangeCustomerMatch(String sdkTaskId,String sdkContextId,JsonNode envelope){
        var entry=AgentAuthorizationScope.current();
        if(entry==null)throw new AuthzException(AuthzErrorCode.AUTHENTICATION_REQUIRED);
        entry.requireRunAssociation();
        var session=entry.session();
        String operation=session.context().allowedOperations().contains("customer.match.all")
                ?"customer.match.all":"customer.match.own";
        session.requirePermission(operation);
        contracts.validateRequest(CUSTOMER,WorkflowContractRegistry.CUSTOMER_MATCH_ACTION,VERSION,envelope);
        var typed=(com.fasterxml.jackson.databind.node.ObjectNode)envelope.deepCopy();
        // 普通输入自报来源不等于已核对话原件，只有本地原消息提取器写 dialogue 引用。
        var criteria=typed.at("/payload/criteria");
        if(criteria.isObject()){
            var source=(com.fasterxml.jackson.databind.node.ObjectNode)criteria;
            if(com.bkanent.common.a2a.workflow.MatchingDemandRuntime.referenceOnly(typed.path("payload"))){
                // 只保留服务器私有原运行已经核实的专用引用，普通自报来源仍清除。
                var marker=com.bkanent.common.a2a.workflow.MatchingDemandRuntime.reopenReference(typed.path("payload"));
                source.remove("provenanceRefs");
                if(marker!=null)source.putArray("provenanceRefs").add(marker.value());
            }else source.remove("provenanceRefs");
        }
        // 新一轮明确增量/业务引用由原 Studio 私有输入核实；不追加任何其他文本或前版条件。
        JsonNode actual=com.bkanent.common.a2a.workflow.MatchingDemandRuntime.referenceOnly(typed.path("payload"))
                ? typed : matchDialogue==null?typed:matchDialogue.enrich(typed);
        return exchange(CUSTOMER,operation,sdkTaskId,sdkContextId,actual);
    }

    /** 只接受已从原WAIT账核实的结构化确认，不调用自然语言提取器或普通模型。 */
    public JsonNode exchangeCustomerMatchResume(String sdkTaskId,String sdkContextId,JsonNode originalWait,JsonNode resume){
        var entry=AgentAuthorizationScope.current();
        if(entry==null)throw new AuthzException(AuthzErrorCode.AUTHENTICATION_REQUIRED);
        entry.requireRunAssociation();
        var session=entry.session();
        String operation=session.context().allowedOperations().contains("customer.match.all")
                ?"customer.match.all":"customer.match.own";
        session.requirePermission(operation);
        contracts.validateResume(CUSTOMER,WorkflowContractRegistry.CUSTOMER_MATCH_ACTION,VERSION,originalWait,resume);
        return exchange(CUSTOMER,operation,sdkTaskId,sdkContextId,resume);
    }

    /** 原明确结束事件仅可委托当前正式档案写操作，不从匹配权推导写权。 */
    public JsonNode exchangeCustomerDemandFinalize(String sdkTaskId,String sessionId,JsonNode envelope,String operation){
        if(!"customer.update.own".equals(operation)&&!"customer.update.all".equals(operation))
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        contracts.validateRequest(CUSTOMER,WorkflowContractRegistry.CUSTOMER_FINALIZE_ACTION,VERSION,envelope);
        var entry=AgentAuthorizationScope.current();
        if(entry==null||entry.executionBinding()==null||!List.of(operation).equals(entry.session().context().allowedOperations()))
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        return exchange(CUSTOMER,operation,sdkTaskId,sessionId,envelope,null,true);
    }

    public boolean recommendationConfigured(){
        return authorization.isEnabled()&&listingUri!=null&&hostnameVerificationEnabled();
    }
    public JsonNode exchangeListingRecommendation(String task,String sessionId,JsonNode envelope){
        var entry=AgentAuthorizationScope.current();
        if(entry==null)throw new AuthzException(AuthzErrorCode.AUTHENTICATION_REQUIRED);
        entry.requireRunAssociation();
        var context=entry.session().context();
        String operation=context.allowedOperations().contains("listing.read.all")?"listing.read.all":"listing.read";
        entry.session().requirePermission(operation);
        contracts.validateRequest(LISTING,"listing.recommendation.prepare",VERSION,envelope);
        return exchange(LISTING,operation,task,sessionId,envelope);
    }

    public JsonNode exchangeListingComparisonPair(String task,String sessionId,JsonNode envelope){
        var entry=AgentAuthorizationScope.current();
        if(entry==null||entry.executionBinding()==null)throw new AuthzException(AuthzErrorCode.AUTHENTICATION_REQUIRED);
        entry.requireRunAssociation();entry.session().requirePermission("compare.report.create");
        contracts.validateRequest(LISTING,"listing.comparison.create-pair",VERSION,envelope);
        return exchange(LISTING,"compare.report.create",task,sessionId,envelope,null,false,true);
    }

    public JsonNode exchangeListingComparisonRead(String task,String sessionId,JsonNode envelope){
        var entry=AgentAuthorizationScope.current();
        if(entry==null)throw new AuthzException(AuthzErrorCode.AUTHENTICATION_REQUIRED);
        entry.requireRunAssociation();entry.session().requirePermission("compare.report.read.own");
        entry.session().requirePermission(entry.session().context().allowedOperations().contains("listing.read.all")?"listing.read.all":"listing.read");
        contracts.validateRequest(LISTING,"listing.comparison.read",VERSION,envelope);
        var result=exchange(LISTING,"compare.report.read.own",task,sessionId,envelope);
        entry.session().requirePermission(entry.session().context().allowedOperations().contains("listing.read.all")?"listing.read.all":"listing.read");
        return result;
    }

    public JsonNode exchangeListingComparisonRegeneration(String task,String sessionId,JsonNode envelope){
        var entry=AgentAuthorizationScope.current();
        if(entry==null||entry.executionBinding()==null)throw new AuthzException(AuthzErrorCode.AUTHENTICATION_REQUIRED);
        entry.requireRunAssociation();entry.session().requirePermission("compare.report.create");
        contracts.validateRequest(LISTING,"listing.comparison.regenerate",VERSION,envelope);
        return exchange(LISTING,"compare.report.create",task,sessionId,envelope,null,false,true);
    }

    public boolean customerMatchingConfigured(){
        return authorization.isEnabled()&&customerUri!=null&&hostnameVerificationEnabled();
    }

    /** Configuration only; this never performs discovery or probes either provider. */
    public boolean configured() {
        return authorization.isEnabled() && listingUri != null && marketingUri != null && hostnameVerificationEnabled();
    }

    public boolean publicationConfigured() {
        return marketingConfigured();
    }

    public boolean marketingConfigured() {
        return authorization.isEnabled() && marketingUri != null && hostnameVerificationEnabled();
    }

    /** Each call uses a fresh physical SDK task supplied by the caller, even for continuations. */
    public JsonNode exchange(String targetAgent, String operation, String sdkTaskId, String sdkContextId, JsonNode envelope) {
        return exchange(targetAgent, operation, sdkTaskId, sdkContextId, envelope, null);
    }

    /**
     * 续作只读预检。先从营销当前版本取冻结引用，再查房源，返回前重新确认草稿仍指向原证据。
     * 该结果不是可跨请求重用的写入凭据，不能触发送审或批准。
     */
    public JsonNode checkTradeDraftSource(String draftId, long revision, String digest) {
        return readTradeListing(draftId, revision, digest, false);
    }

    public JsonNode findCaseAlternatives(String draftId, long revision, String digest) {
        return readTradeListing(draftId, revision, digest, true);
    }

    private JsonNode readTradeListing(String draftId, long revision, String digest, boolean alternatives) {
        var entry = AgentAuthorizationScope.current();
        if (entry == null) throw new AuthzException(AuthzErrorCode.AUTHENTICATION_REQUIRED);
        entry.requireRunAssociation();
        var session = entry.session();
        session.requirePermission(WRITE);
        session.requirePermission("listing.read");
        var request = mapper.createObjectNode().put("draftId", draftId).put("revision", revision).put("contentDigest", digest);
        String run = session.context().runId();
        String context = session.context().sessionId();
        var prepared = readCurrentTradeDraft(run, context, request);
        var source = prepared.path("source");
        JsonNode listingInput = source;
        if (alternatives) {
            // 草稿标识只用于核查本人的确切案例，不信客户端的房源、区域或旧成交价。
            if (!"COMPLETED_CASE".equals(source.path("marketingUse").textValue())) {
                throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
            }
            var exact = mapper.createObjectNode();
            for (String field : List.of("listingRef", "expectedListingVersion", "expectedBasisRef")) {
                exact.set(field, source.path(field));
            }
            listingInput = exact;
        }
        var authority = exchange(LISTING, "listing.read", UUID.randomUUID().toString(), context,
                tradeRequest(run, LISTING, alternatives ? CASE_ALTERNATIVES : TRADE_LISTING_CHECK, listingInput));
        requireTradeSuccess(authority);
        if (!"AVAILABLE".equals(authority.at("/payload/status").textValue())) {
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        }
        if (!prepared.equals(readCurrentTradeDraft(run, context, request))) {
            throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        }
        return authority.at(alternatives ? "/payload/items" : "/payload/source").deepCopy();
    }

    public JsonNode readTradePendingReview(String draftId, long revision, String digest) {
        return exchangeTradeReview(TRADE_PENDING_REVIEW,
                mapper.createObjectNode().put("draftId", draftId).put("revision", revision).put("contentDigest", digest));
    }

    public JsonNode readTradePendingImage(String draftId, long revision, String digest, String packet, String previewDigest) {
        return exchangeTradeReview(TRADE_PENDING_IMAGE, mapper.createObjectNode().put("draftId", draftId)
                .put("revision", revision).put("contentDigest", digest).put("packetId", packet).put("previewSha256", previewDigest));
    }

    public JsonNode readTradeSaleConversions(String contentId, long revision, String contentHash, int page, int pageSize) {
        return readTradeSaleConversions(contentId, revision, contentHash, page, pageSize, false);
    }

    public JsonNode readTradeSaleConversions(String contentId, long revision, String contentHash, int page, int pageSize,
                                             boolean includePending) {
        return readTradeSaleConversions(contentId, revision, contentHash, page, pageSize, includePending, false);
    }

    public JsonNode readTradeSaleConversions(String contentId, long revision, String contentHash, int page, int pageSize,
                                             boolean includePending, boolean includeGroup) {
        if (includeGroup && !includePending) throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        var entry = AgentAuthorizationScope.current();
        if (entry == null) throw new AuthzException(AuthzErrorCode.AUTHENTICATION_REQUIRED);
        entry.requireRunAssociation();
        var session = entry.session();
        session.requirePermission(WRITE);
        session.requirePermission("listing.read");
        if (includePending) session.requirePermission(REVIEW);
        var request = mapper.createObjectNode().put("page", page).put("pageSize", pageSize);
        request.putObject("origin").put("contentId", contentId).put("revision", revision).put("contentHash", contentHash);
        String action = includeGroup ? TRADE_SALE_GROUP_PENDING : includePending ? TRADE_SALE_PENDING : TRADE_SALE_CONVERSIONS;
        var result = exchange(MARKETING, includePending ? REVIEW : WRITE, UUID.randomUUID().toString(), session.context().sessionId(),
                tradeRequest(session.context().runId(), MARKETING, action, request));
        requireTradeSuccess(result);
        session.requirePermission("listing.read");
        if (includePending) session.requirePermission(REVIEW);
        return result.path("payload").deepCopy();
    }

    public JsonNode createSaleShowcase(String originalRun, String requestId, String contentId, long revision, String contentHash) {
        var entry = AgentAuthorizationScope.current();
        if (entry == null) throw new AuthzException(AuthzErrorCode.AUTHENTICATION_REQUIRED);
        entry.requireRunAssociation();
        var session = entry.session();
        session.requirePermission(WRITE);
        session.requirePermission("listing.read");
        var payload = mapper.createObjectNode().put("originalRunId", originalRun).put("requestId", requestId);
        payload.putObject("origin").put("contentId", contentId).put("revision", revision).put("contentHash", contentHash);
        var result = exchange(MARKETING, WRITE, UUID.randomUUID().toString(), session.context().sessionId(),
                tradeRequest(session.context().runId(), MARKETING, SALE_SHOWCASE_CREATE, payload));
        requireTradeSuccess(result);
        return result.path("payload").deepCopy();
    }

    public JsonNode submitTradeConversion(JsonNode command, boolean image) {
        return submitTradeConversion(command, image ? TRADE_CONVERSION_IMAGE_SUBMIT : TRADE_CONVERSION_SUBMIT);
    }

    public JsonNode submitTradeConversionGroup(JsonNode command) {
        return submitTradeConversion(command, TRADE_CONVERSION_GROUP_SUBMIT);
    }

    private JsonNode submitTradeConversion(JsonNode command, String action) {
        var entry = AgentAuthorizationScope.current();
        if (entry == null) throw new AuthzException(AuthzErrorCode.AUTHENTICATION_REQUIRED);
        entry.requireRunAssociation();
        var session = entry.session();
        session.requirePermission(WRITE);
        session.requirePermission("listing.read");
        var result = exchange(MARKETING, WRITE, UUID.randomUUID().toString(), session.context().sessionId(),
                tradeRequest(session.context().runId(), MARKETING, action, command));
        requireTradeSuccess(result);
        session.requirePermission("listing.read");
        return result.path("payload").deepCopy();
    }

    public JsonNode decideTradeConversion(JsonNode command) {
        return exchangeTradeReview(TRADE_CONVERSION_DECIDE, command);
    }

    public JsonNode returnTradeConversionImage(JsonNode command) {
        return exchangeTradeReview(TRADE_IMAGE_RETURN, command);
    }

    public JsonNode confirmTradeConversionImage(JsonNode command) {
        return exchangeTradeReview(TRADE_IMAGE_CONFIRM, command);
    }

    public JsonNode decideTradeConversionGroup(JsonNode command) {
        return exchangeTradeReview(TRADE_CONVERSION_GROUP_DECIDE, command);
    }

    private JsonNode exchangeTradeReview(String action, JsonNode request) {
        var entry = AgentAuthorizationScope.current();
        if (entry == null) throw new AuthzException(AuthzErrorCode.AUTHENTICATION_REQUIRED);
        entry.requireRunAssociation();
        var session = entry.session();
        session.requirePermission(WRITE);
        session.requirePermission("listing.read");
        session.requirePermission(REVIEW);
        var result = exchange(MARKETING, REVIEW, UUID.randomUUID().toString(), session.context().sessionId(),
                tradeRequest(session.context().runId(), MARKETING, action, request));
        requireTradeSuccess(result);
        session.requirePermission(WRITE);
        session.requirePermission("listing.read");
        session.requirePermission(REVIEW);
        return result.path("payload").deepCopy();
    }

    private JsonNode readCurrentTradeDraft(String run, String context, JsonNode request) {
        var result = exchange(MARKETING, WRITE, UUID.randomUUID().toString(), context,
                tradeRequest(run, MARKETING, TRADE_DRAFT_SOURCE, request));
        requireTradeSuccess(result);
        return result.path("payload");
    }

    private static void requireTradeSuccess(JsonNode result) {
        if ("FAILED".equals(result.path("status").textValue())) {
            switch (result.at("/payload/code").asText()) {
                case "SOURCE_VERSION_CONFLICT", "CONTEXT_CONFLICT" -> throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
                case "PERMISSION_DENIED", "FORBIDDEN" -> throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
                case "AUTHENTICATION_REQUIRED", "AUTHENTICATION_FAILED", "AUTHENTICATION_EXPIRED", "EXPIRED" ->
                        throw new AuthzException(AuthzErrorCode.AUTHENTICATION_REQUIRED);
                default -> throw new TransportException();
            }
        }
        if (!"SUCCEEDED".equals(result.path("status").textValue())) throw new ProtocolException();
    }

    private JsonNode tradeRequest(String run, String target, String action, JsonNode payload) {
        String id = UUID.randomUUID().toString();
        var message = mapper.createObjectNode().put("schemaVersion", VERSION).put("kind", "REQUEST").put("messageId", id)
                .put("workflowId", run).put("sourceAgent", "supervisor").put("targetAgent", target).put("action", action)
                .put("contractVersion", VERSION).put("sentAt", Instant.now().toString()).put("idempotencyKey", id);
        message.set("payload", payload.deepCopy());
        return message;
    }

    /** Only the fixed human publication lane may send this action; it never needs Listing. */
    public JsonNode exchangePublication(long department, String operation, String sdkTaskId, String sdkContextId,
                                        JsonNode envelope) {
        if (department <= 0) throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        return exchange(MARKETING, operation, sdkTaskId, sdkContextId, envelope, department);
    }

    private JsonNode exchange(String targetAgent, String operation, String sdkTaskId, String sdkContextId,
                              JsonNode envelope, Long department) {
        return exchange(targetAgent,operation,sdkTaskId,sdkContextId,envelope,department,false);
    }

    private JsonNode exchange(String targetAgent,String operation,String sdkTaskId,String sdkContextId,
                              JsonNode envelope,Long department,boolean explicitClosure) {
        return exchange(targetAgent,operation,sdkTaskId,sdkContextId,envelope,department,explicitClosure,false);
    }
    private JsonNode exchange(String targetAgent,String operation,String sdkTaskId,String sdkContextId,
                              JsonNode envelope,Long department,boolean explicitClosure,boolean explicitPair) {
        requireId(sdkTaskId);
        requireId(sdkContextId);
        if (envelope == null || !envelope.isObject()) throw new IllegalArgumentException("Workflow envelope is required");
        JsonNode outbound = envelope.deepCopy();
        String action = outbound.path("action").asText();
        if(Set.of("listing.comparison.create-pair","listing.comparison.regenerate").contains(action)&&!explicitPair)
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        if(WorkflowContractRegistry.CUSTOMER_FINALIZE_ACTION.equals(action)&&!explicitClosure)
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        String kind = outbound.path("kind").asText();
        boolean publication = department != null;
        Route route = publication ? requirePublicationRoute(action, kind, operation, outbound)
                : requireRoute(targetAgent, action, kind, operation);
        contracts.validateOutbound(targetAgent, action, WorkflowContractRegistry.supervisedVersion(targetAgent, action, outbound), outbound);
        if (!(Set.of("listing.recommendation.prepare","listing.comparison.create-pair","listing.comparison.regenerate","listing.comparison.read").contains(action)?recommendationConfigured():CUSTOMER.equals(targetAgent)?customerMatchingConfigured():(publication || isDraftImageAdjustment(action) || isTradeReviewRead(action) || isTradeReviewDecision(action) || TRADE_SALE_CONVERSIONS.equals(action) || SALE_SHOWCASE_CREATE.equals(action) || TRADE_CONVERSION_SUBMIT.equals(action) || TRADE_CONVERSION_IMAGE_SUBMIT.equals(action)
                || TRADE_CONVERSION_GROUP_SUBMIT.equals(action)
                ? marketingConfigured() : configured()))) {
            throw new TransportException();
        }

        var entry = AgentAuthorizationScope.current();
        if (entry == null) throw new AuthzException(AuthzErrorCode.AUTHENTICATION_REQUIRED);
        requireScope(entry, operation, sdkContextId, outbound, department);
        var session = entry.session();
        long leaseDeadline = session.effectiveDeadlineEpochSecond();
        responseTimeout(leaseDeadline);
        String rpcId = UUID.randomUUID().toString();
        Map<String, Object> data = mapper.convertValue(outbound, new TypeReference<>() { });
        Message message = new Message(Message.Role.USER, List.of(new DataPart(data)),
                outbound.path("messageId").textValue(), sdkContextId, sdkTaskId, List.of(), Map.of());
        var params = new MessageSendParams(message,
                new MessageSendConfiguration(List.of("application/json"), 0, null, true), Map.of());
        SendMessageResponse response;
        try {
            response = clients.create(route.endpoint(), () -> {
                requireScope(entry, operation, sdkContextId, outbound, department);
                return BeaconA2aHttpClient.Identity.versioned(route.audience(), session.context(), session.freshness(),
                        operation, authorization.getCallerService(), authorization.getKeyId(), authorization.signingKey());
            }, () -> responseTimeout(Math.min(leaseDeadline, session.effectiveDeadlineEpochSecond())))
                    .sendMessage(rpcId, params);
        } catch (A2AServerException unavailable) {
            // SDK exceptions may contain arbitrary response bodies. Do not propagate the cause.
            throw new TransportException();
        }
        requireScope(entry, operation, sdkContextId, outbound, department);
        return result(targetAgent, action, rpcId, sdkTaskId, sdkContextId, outbound, response);
    }

    private static ClientFactory officialClients(A2aBeaconAuthentication beacon) {
        // Keep normal JDK trust and hostname checks; never follow redirects or discover these fixed peers.
        var http = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_2)
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(CONNECT_TIMEOUT)
                .proxy(HttpClient.Builder.NO_PROXY)
                .build();
        return officialClients(beacon, http);
    }

    static ClientFactory officialClients(A2aBeaconAuthentication beacon, HttpClient http) {
        return (uri, identity, timeout) -> new A2AClient(
                new BeaconA2aHttpClient(new JdkA2AHttpClient(http, timeout), beacon, identity), uri.toASCIIString());
    }

    private static Duration responseTimeout(long leaseDeadlineEpochSecond) {
        Duration remaining = Duration.between(Instant.now(), Instant.ofEpochSecond(leaseDeadlineEpochSecond));
        if (remaining.isNegative() || remaining.isZero()) throw new AuthzException(AuthzErrorCode.EXPIRED);
        return remaining.compareTo(RESPONSE_TIMEOUT) < 0 ? remaining : RESPONSE_TIMEOUT;
    }

    private static void requireScope(AgentAuthorizationScope.Entry entry, String operation, String contextId,
                                     JsonNode outbound, Long department) {
        if (AgentAuthorizationScope.current() != entry) throw new AuthzException(AuthzErrorCode.AUTHENTICATION_REQUIRED);
        entry.requireRunAssociation();
        var session = entry.session();
        var context = session.context();
        if (!contextId.equals(context.sessionId()) || !outbound.path("workflowId").textValue().equals(context.runId())) {
            throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        }
        session.requirePermission(operation);
        if (!context.allowedOperations().contains(operation)) throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        if("listing.comparison.read".equals(outbound.path("action").asText())){
            String source=context.allowedOperations().contains("listing.read.all")?"listing.read.all":"listing.read";
            session.requirePermission(source);
            if(!context.allowedOperations().contains(source))throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        }
        if (department != null && (!department.equals(context.departmentId())
                || !List.of(operation).equals(context.allowedOperations()))) {
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        }
    }

    private Route requirePublicationRoute(String action, String kind, String operation, JsonNode outbound) {
        if (PUBLICATION.equals(action)) {
            if ("REQUEST".equals(kind) && PUBLICATION_PREPARE.equals(operation)) {
                return new Route(marketingUri, "marketing-content-service");
            }
            if ("RESUME_HUMAN".equals(kind) && PUBLICATION_PUBLISH.equals(operation)) {
                String decision = outbound.at("/payload/decision").asText();
                String humanAction = outbound.at("/payload/humanAction").asText();
                if (("PUBLISH".equals(decision) && "marketing.confirm-publish".equals(humanAction))
                        || ("CHECK_LOGIN".equals(decision) && "marketing.restore-channel-login".equals(humanAction))) {
                    return new Route(marketingUri, "marketing-content-service");
                }
            }
        }
        if ((PUBLICATION_MARK.equals(action) || PUBLICATION_VERIFY.equals(action)) && "REQUEST".equals(kind)
                && (PUBLICATION_PUBLISH.equals(operation) || PUBLICATION_MANAGE.equals(operation))) {
            return new Route(marketingUri, "marketing-content-service");
        }
        if (PUBLICATION_RESEND.equals(action) && PUBLICATION_PUBLISH.equals(operation)) {
            String decision = outbound.at("/payload/decision").asText();
            String humanAction = outbound.at("/payload/humanAction").asText();
            if ("REQUEST".equals(kind) || ("RESUME_HUMAN".equals(kind)
                    && (("REPUBLISH".equals(decision) && "marketing.confirm-republish".equals(humanAction))
                    || ("CHECK_LOGIN".equals(decision) && "marketing.restore-channel-login".equals(humanAction))))) {
                return new Route(marketingUri, "marketing-content-service");
            }
        }
        throw new IllegalArgumentException("Unsupported supervised publication operation");
    }

    private Route requireRoute(String target, String action, String kind, String operation) {
        if(CUSTOMER.equals(target)&&WorkflowContractRegistry.CUSTOMER_FINALIZE_ACTION.equals(action)&&"REQUEST".equals(kind)
                &&("customer.update.own".equals(operation)||"customer.update.all".equals(operation))){
            return new Route(customerUri,"customer-service");
        }
        if(CUSTOMER.equals(target)&&WorkflowContractRegistry.CUSTOMER_MATCH_ACTION.equals(action)&&("REQUEST".equals(kind)||"RESUME_HUMAN".equals(kind))
                &&("customer.match.own".equals(operation)||"customer.match.all".equals(operation))){
            return new Route(customerUri,"customer-service");
        }
        if(LISTING.equals(target)&&Set.of("listing.comparison.create-pair","listing.comparison.regenerate").contains(action)&&"REQUEST".equals(kind)
                &&"compare.report.create".equals(operation))return new Route(listingUri,"listing-master-service");
        if(LISTING.equals(target)&&"listing.comparison.read".equals(action)&&"REQUEST".equals(kind)
                &&"compare.report.read.own".equals(operation))return new Route(listingUri,"listing-master-service");
        if(LISTING.equals(target)&&"listing.recommendation.prepare".equals(action)&&"REQUEST".equals(kind)
                &&Set.of("listing.read","listing.read.all").contains(operation))return new Route(listingUri,"listing-master-service");
        if (LISTING.equals(target) && ("listing.snapshot.read".equals(action) || TRADE_LISTING_CHECK.equals(action) || CASE_ALTERNATIVES.equals(action)) && "REQUEST".equals(kind)
                && "listing.read".equals(operation)) {
            return new Route(listingUri, "listing-master-service");
        }
        if (MARKETING.equals(target) && ("REQUEST".equals(kind) || "RESUME_HUMAN".equals(kind) || "RESUME_DOMAIN".equals(kind))) {
            boolean tradeRead = "REQUEST".equals(kind) && ((TRADE_DRAFT_SOURCE.equals(action) || TRADE_SALE_CONVERSIONS.equals(action))
                    && WRITE.equals(operation) || isTradeReviewRead(action) && REVIEW.equals(operation));
            boolean save = "marketing.draft.save".equals(action) && !"RESUME_HUMAN".equals(kind) && WRITE.equals(operation);
            boolean submit = ("marketing.draft.submit".equals(action) || "marketing.draft.submit-with-images".equals(action)
                    || DRAFT_SUBMIT_LICENSED_IMAGES.equals(action))
                    && ("REQUEST".equals(kind) ? WRITE : REVIEW).equals(operation);
            boolean refresh = isDraftImageAdjustment(action) && "REQUEST".equals(kind) && WRITE.equals(operation);
            boolean showcase = "REQUEST".equals(kind) && (SALE_SHOWCASE_CREATE.equals(action)
                    || TRADE_CONVERSION_SUBMIT.equals(action) || TRADE_CONVERSION_IMAGE_SUBMIT.equals(action)
                    || TRADE_CONVERSION_GROUP_SUBMIT.equals(action)) && WRITE.equals(operation);
            boolean decide = "REQUEST".equals(kind) && isTradeReviewDecision(action) && REVIEW.equals(operation);
            boolean apply = "marketing.publication.apply-v2".equals(action) && !"RESUME_HUMAN".equals(kind) && WRITE.equals(operation);
            if (save || submit || refresh || tradeRead || showcase || decide || apply) return new Route(marketingUri, "marketing-content-service");
        }
        throw new IllegalArgumentException("Unsupported supervised workflow operation");
    }

    private static boolean isTradeReviewDecision(String action) {
        return TRADE_CONVERSION_DECIDE.equals(action) || TRADE_IMAGE_RETURN.equals(action) || TRADE_IMAGE_CONFIRM.equals(action)
                || TRADE_CONVERSION_GROUP_DECIDE.equals(action);
    }

    private static boolean isTradeReviewRead(String action) {
        return TRADE_PENDING_REVIEW.equals(action) || TRADE_PENDING_IMAGE.equals(action) || TRADE_SALE_PENDING.equals(action)
                || TRADE_SALE_GROUP_PENDING.equals(action);
    }

    public static boolean isDraftImageAdjustment(String action) {
        return DRAFT_REFRESH_IMAGES.equals(action) || DRAFT_REPLACE_IMAGES.equals(action);
    }

    private JsonNode result(String target, String action, String rpcId, String taskId, String contextId,
                            JsonNode outbound, SendMessageResponse response) {
        if (response == null || !"2.0".equals(response.getJsonrpc()) || !rpcId.equals(response.getId())
                || !(response.getResult() instanceof Task task) || !taskId.equals(task.getId())
                || !contextId.equals(task.getContextId()) || task.getStatus() == null
                || task.getArtifacts() == null || task.getArtifacts().size() != 1) throw new ProtocolException();
        Artifact artifact = task.getArtifacts().get(0);
        if (artifact == null || artifact.parts() == null || artifact.parts().size() != 1
                || !(artifact.parts().get(0) instanceof DataPart data) || data.getData() == null
                || data.getMetadata() != null && !data.getMetadata().isEmpty()) throw new ProtocolException();
        JsonNode envelope;
        try {
            envelope = mapper.valueToTree(data.getData());
            contracts.validateResponse(target, action, WorkflowContractRegistry.supervisedVersion(target, action, outbound), outbound, envelope);
        } catch (IllegalArgumentException invalid) {
            throw new ProtocolException();
        }
        TaskState expected = switch (envelope.path("status").textValue()) {
            case "WAITING_HUMAN", "WAITING_DOMAIN" -> TaskState.INPUT_REQUIRED;
            case "SUCCEEDED" -> TaskState.COMPLETED;
            case "FAILED" -> TaskState.FAILED;
            default -> throw new ProtocolException();
        };
        boolean terminal = expected.isFinal();
        String artifactName = terminal ? A2aTerminalAction.RESULT_ARTIFACT : A2aTerminalAction.BUSINESS_WAIT_ARTIFACT;
        if (task.getStatus().state() != expected || !artifactName.equals(artifact.name())
                || !(target + ":" + taskId + ":" + artifactName).equals(artifact.artifactId())
                || !Map.of("terminal", terminal).equals(artifact.metadata())) throw new ProtocolException();
        return envelope;
    }

    static URI pinnedUri(String value) {
        if (value == null || value.isEmpty()) return null;
        try {
            URI uri = new URI(value).parseServerAuthority();
            int port = uri.getPort();
            if ("https".equals(uri.getScheme()) && uri.getHost() != null && uri.getRawUserInfo() == null
                    && "/a2a".equals(uri.getRawPath()) && uri.getRawQuery() == null && uri.getRawFragment() == null
                    && !uri.getRawAuthority().endsWith(":") && (port == -1 || port > 0 && port <= 65535)) return uri;
        } catch (java.net.URISyntaxException invalid) {
            // Do not log the rejected URI; a misconfiguration may contain credentials.
        }
        throw new IllegalArgumentException("Invalid supervised workflow endpoint; expected pinned HTTPS /a2a URI");
    }

    private static boolean hostnameVerificationEnabled() {
        String disabled = System.getProperty("jdk.internal.httpclient.disableHostnameVerification");
        return disabled == null || !disabled.isEmpty() && !Boolean.parseBoolean(disabled);
    }

    private static void requireId(String id) {
        if (id == null || !ID.matcher(id).matches()) throw new IllegalArgumentException("Invalid SDK task or context ID");
    }

    @FunctionalInterface
    interface ClientFactory {
        A2AClient create(URI endpoint, Supplier<BeaconA2aHttpClient.Identity> identity, Supplier<Duration> timeout);
    }

    private record Route(URI endpoint, String audience) { }

    public static final class ProtocolException extends IllegalStateException {
        public ProtocolException() { super("Invalid supervised workflow A2A response"); }
    }

    public static final class TransportException extends IllegalStateException {
        public TransportException() { super("Supervised workflow A2A transport unavailable"); }
    }
}
