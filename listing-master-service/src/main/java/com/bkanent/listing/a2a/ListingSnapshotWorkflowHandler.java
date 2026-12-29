package com.bkanent.listing.a2a;

import com.bkanent.common.a2a.A2aInputException;
import com.bkanent.common.a2a.A2aCredentialContext;
import com.bkanent.common.a2a.A2aTerminalAction;
import com.bkanent.common.a2a.workflow.WorkflowContractRegistry;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.listing.ListingMoney;
import com.bkanent.common.listing.ListingMarketingCandidateCheckInput;
import com.bkanent.common.listing.ListingRef;
import com.bkanent.common.listing.ListingSourceSnapshot;
import com.bkanent.common.listing.ListingSourceStatus;
import com.bkanent.common.rag.RagException;
import com.bkanent.listing.source.ListingBusinessApiException;
import com.bkanent.listing.source.ListingBusinessSourceService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.a2a.server.agentexecution.RequestContext;
import io.a2a.spec.DataPart;
import io.a2a.spec.Message;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/** 房源域只读动作分派：旧在售快照和独立交易依据各走自己的契约。 */
@Component
public final class ListingSnapshotWorkflowHandler implements A2aTerminalAction {
    private static final String AGENT = "listing-agent";
    private static final String ACTION = "listing.snapshot.read";
    private static final String TRADE_CHECK = "listing.marketing.trade-source.check";
    private static final String CASE_ALTERNATIVES = "listing.marketing.case-alternatives.read";
    private static final String VERSION = "1.0";

    private final ListingBusinessSourceService source;
    private final ObjectMapper mapper;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private ListingRecommendationService recommendations;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private ListingComparisonPairService pairs;
    private final WorkflowContractRegistry contracts = new WorkflowContractRegistry();

    public ListingSnapshotWorkflowHandler(ListingBusinessSourceService source, ObjectMapper mapper) {
        this.source = source;
        this.mapper = mapper;
    }

    @Override
    public JsonNode handle(RequestContext context) {
        Message message = context.getMessage();
        if (message == null) return null;
        var parts = message.getParts();
        if (parts.stream().noneMatch(part -> part instanceof DataPart data && workflowData(data.getData()))) return null;
        if (message.getRole() != Message.Role.USER || parts.size() != 1 || !(parts.get(0) instanceof DataPart data)) {
            throw invalidRequest();
        }

        JsonNode request = mapper.valueToTree(data.getData());
        String action = request.path("action").textValue();
        if (contracts.isComparisonAction(action)) return comparisonRequest(request, action, context.getContextId());
        // 新动作单独路由；旧在售请求不接受交易用途字段，也不回交易证据。
        if (TRADE_CHECK.equals(request.path("action").textValue())) return checkTradeSource(request, false);
        if (CASE_ALTERNATIVES.equals(request.path("action").textValue())) return checkTradeSource(request, true);
        ListingRef ref;
        try {
            contracts.validateRequest(AGENT, ACTION, VERSION, request);
            JsonNode listingRef = request.path("payload").path("listingRef");
            String sourceId = listingRef.path("sourceId").textValue();
            Long.parseLong(sourceId);
            ref = new ListingRef(listingRef.path("sourceSystem").textValue(), sourceId);
        } catch (IllegalArgumentException failure) {
            throw invalidRequest();
        }

        ObjectNode result = mapper.createObjectNode()
                .put("schemaVersion", VERSION).put("kind", "RESULT").put("messageId", UUID.randomUUID().toString())
                .put("workflowId", request.path("workflowId").textValue()).put("inReplyTo", request.path("messageId").textValue())
                .put("sourceAgent", AGENT).put("targetAgent", "supervisor").put("action", ACTION)
                .put("contractVersion", VERSION).put("sentAt", Instant.now().toString()).put("status", "SUCCEEDED");
        try {
            var item = source.readWorkflowSnapshot(ref,request.at("/payload/purpose").textValue(),request.path("workflowId").textValue());
            if (item.status() == ListingSourceStatus.NOT_ACCESSIBLE) {
                result.putObject("payload").put("status", "UNAVAILABLE");
            } else {
                result.putObject("payload").put("status", "AVAILABLE")
                        .set("snapshot", snapshot(item.snapshot()));
            }
            contracts.validateResponse(AGENT, ACTION, VERSION, request, result);
        } catch (AuthzException failure) {
            fail(result, failure.code().name(), "Listing read is not authorized", "NONE");
        } catch (RagException failure) {
            fail(result, failure.code().name(), "Listing authorization could not be verified", "NONE");
        } catch (ListingBusinessApiException | IllegalArgumentException failure) {
            fail(result, "DEPENDENCY_UNAVAILABLE", "Current listing facts could not be verified", "SAFE_RETRY");
        }
        contracts.validateResponse(AGENT, ACTION, VERSION, request, result);
        return result;
    }

    private JsonNode comparisonRequest(JsonNode request, String action,String session) {
        try {
            contracts.validateRequest(AGENT, action, VERSION, request);
        } catch (IllegalArgumentException invalid) {
            throw invalidRequest();
        }
        var result = mapper.createObjectNode().put("schemaVersion", VERSION).put("kind", "RESULT")
                .put("messageId", UUID.randomUUID().toString()).put("workflowId", request.path("workflowId").textValue())
                .put("inReplyTo", request.path("messageId").textValue()).put("sourceAgent", AGENT)
                .put("targetAgent", "supervisor").put("action", action).put("contractVersion", VERSION)
                .put("sentAt", Instant.now().toString());
        // 已登记不代表已接通事实；不得转到通用模型生成伪报告或空推荐。
        var lease = A2aCredentialContext.required();
        if (!lease.versioned() || !request.path("workflowId").textValue().equals(lease.authorizationContext().runId())) {
            fail(result, "CONTEXT_CONFLICT", "工作流与委托上下文不一致", "NONE");
        } else if(ListingRecommendationService.ACTION.equals(action)&&recommendations!=null){
            try{
                var payload=recommendations.prepare(session,request);
                result.put("status","SUCCEEDED").set("payload",payload);
            }catch(AuthzException denied){fail(result,denied.code().name(),"当前推荐来源或权限无法使用","NONE");}
            catch(RagException denied){fail(result,denied.code().name(),"当前房源来源无法核实","NONE");}
            catch(IllegalArgumentException invalid){fail(result,"INVALID_ARGUMENT","推荐条件或来源不一致","NONE");}
            catch(RuntimeException unavailable){fail(result,"DEPENDENCY_UNAVAILABLE","未取得完整可核实的候选","SAFE_RETRY");}
        } else if(java.util.Set.of(ListingComparisonPairService.ACTION,ListingComparisonPairService.REGENERATE,ListingComparisonPairService.READ).contains(action)&&pairs!=null){
            try{result.put("status","SUCCEEDED").set("payload",switch(action){
                case ListingComparisonPairService.READ -> pairs.read(session,request);
                case ListingComparisonPairService.REGENERATE -> pairs.regenerate(session,request);
                default -> pairs.create(session,request);
            });}
            catch(com.bkanent.listing.comparison.ListingComparisonException e){fail(result,e.code(),"房源来源版本或条件已变化，请重新核对选择","NONE");}
            catch(AuthzException e){fail(result,e.code().name(),"当前选择或权限无法使用","NONE");}
            catch(RagException e){fail(result,e.code().name(),"当前选择不是可用在售来源","NONE");}
            catch(IllegalArgumentException invalid){fail(result,"INVALID_ARGUMENT","请选择两套不同且符合条件的房源","NONE");}
            catch(RuntimeException unavailable){fail(result,"DEPENDENCY_UNAVAILABLE","未能核实实际报告","SAFE_RETRY");}
        } else {
            fail(result, "COMPARISON_ACTION_NOT_READY", "动作契约已登记，业务办理尚未开放", "NONE");
        }
        contracts.validateResponse(AGENT, action, VERSION, request, result);
        return result;
    }

    private JsonNode checkTradeSource(JsonNode request, boolean alternatives) {
        String action = alternatives ? CASE_ALTERNATIVES : TRADE_CHECK;
        ListingMarketingCandidateCheckInput input;
        try {
            contracts.validateRequest(AGENT, action, VERSION, request);
            var payload = request.path("payload");
            var ref = payload.path("listingRef");
            Long.parseLong(ref.path("sourceId").textValue());
            input = new ListingMarketingCandidateCheckInput(new ListingRef(ref.path("sourceSystem").textValue(),
                    ref.path("sourceId").textValue()), alternatives ? "COMPLETED_CASE" : payload.path("marketingUse").textValue(),
                    payload.path("expectedListingVersion").textValue(), payload.path("expectedBasisRef").textValue());
        } catch (IllegalArgumentException failure) {
            throw invalidRequest();
        }
        var result = mapper.createObjectNode()
                .put("schemaVersion", VERSION).put("kind", "RESULT").put("messageId", UUID.randomUUID().toString())
                .put("workflowId", request.path("workflowId").textValue()).put("inReplyTo", request.path("messageId").textValue())
                .put("sourceAgent", AGENT).put("targetAgent", "supervisor").put("action", action)
                .put("contractVersion", VERSION).put("sentAt", Instant.now().toString()).put("status", "SUCCEEDED");
        try {
            var lease = A2aCredentialContext.required();
            // 确切请求的工作流也必须属于同一个已验签运行，不能串到另一个待办。
            if (!lease.versioned() || !request.path("workflowId").textValue().equals(lease.authorizationContext().runId())) {
                throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
            }
            var payload = result.putObject("payload");
            if (alternatives) {
                var items = source.findWorkflowCaseAlternatives(input);
                if (items == null) {
                    payload.put("status", "UNAVAILABLE");
                } else {
                    payload.put("status", "AVAILABLE").set("case", request.path("payload").deepCopy());
                    payload.set("items", mapper.valueToTree(items));
                }
            } else {
                var item = source.checkWorkflowTradeSource(input);
                if (item == null) {
                    // 不存在、无权或已失效统一回不可用，不泄露其他成交记录。
                    payload.put("status", "UNAVAILABLE");
                } else {
                    var checked = payload.put("status", "AVAILABLE").putObject("source");
                    checked.set("listingRef", mapper.valueToTree(item.listingRef()));
                    checked.put("marketingUse", item.marketingUse()).put("listingVersion", item.listingVersion())
                            .put("basisRef", item.basisRef()).put("observedAt", item.observedAt())
                            .put("actualListingStatus", item.actualListingStatus());
                }
            }
            contracts.validateResponse(AGENT, action, VERSION, request, result);
        } catch (AuthzException failure) {
            fail(result, failure.code().name(), "Trade source read is not authorized", "NONE");
        } catch (RagException failure) {
            fail(result, failure.code().name(), "Listing authorization could not be verified", "NONE");
        } catch (ListingBusinessApiException failure) {
            if ("SOURCE_VERSION_CONFLICT".equals(failure.code())) {
                fail(result, failure.code(), "Expected trade source is no longer current", "NONE");
            } else {
                fail(result, "DEPENDENCY_UNAVAILABLE", "Current trade facts could not be verified", "SAFE_RETRY");
            }
        } catch (IllegalArgumentException failure) {
            fail(result, "DEPENDENCY_UNAVAILABLE", "Current trade facts could not be verified", "SAFE_RETRY");
        }
        contracts.validateResponse(AGENT, action, VERSION, request, result);
        return result;
    }

    private ObjectNode snapshot(ListingSourceSnapshot snapshot) {
        var facts = snapshot.facts();
        ListingMoney price = facts.totalPrice();
        if (!"ON_SALE".equals(facts.attributes().get("status")) || price == null
                || !"CNY".equals(price.currency()) || price.unit() != ListingMoney.Unit.YUAN) {
            throw new IllegalArgumentException("Invalid listing source facts");
        }
        ObjectNode result = mapper.createObjectNode()
                .put("listingId", snapshot.listingRef().sourceId()).put("listingVersion", snapshot.revision())
                .put("contentHash", snapshot.contentHash()).put("observedAt", snapshot.observedAt().toString())
                .put("askingPriceYuan", price.amount()).put("listingStatus", "ON_SALE");
        result.putObject("facts").put("title", facts.title()).put("layout", facts.attributes().get("layout"))
                .put("areaSquareMetres", facts.areaSquareMetres());
        return result;
    }

    private boolean workflowData(Map<String, Object> data) {
        return data != null && ((data.get("action") instanceof String action && contracts.isComparisonAction(action)) || ACTION.equals(data.get("action")) || TRADE_CHECK.equals(data.get("action")) || CASE_ALTERNATIVES.equals(data.get("action")) || data.containsKey("workflowId")
                || data.containsKey("contractVersion") && (data.containsKey("action") || data.containsKey("kind")));
    }

    private static A2aInputException invalidRequest() {
        return new A2aInputException("INVALID_WORKFLOW_REQUEST", "Invalid Listing workflow request");
    }

    private static void fail(ObjectNode result, String code, String message, String recovery) {
        result.put("status", "FAILED").putObject("payload")
                .put("code", code).put("message", message).put("recovery", recovery);
    }
}
