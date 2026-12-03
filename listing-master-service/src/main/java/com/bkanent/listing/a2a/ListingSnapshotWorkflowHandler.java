package com.bkanent.listing.a2a;

import com.bkanent.common.a2a.A2aInputException;
import com.bkanent.common.a2a.A2aTerminalAction;
import com.bkanent.common.a2a.workflow.WorkflowContractRegistry;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.listing.ListingMoney;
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

/** Listing's registered 1.0 point read. No trade evidence or marketing materials are inferred here. */
@Component
public final class ListingSnapshotWorkflowHandler implements A2aTerminalAction {
    private static final String AGENT = "listing-agent";
    private static final String ACTION = "listing.snapshot.read";
    private static final String VERSION = "1.0";

    private final ListingBusinessSourceService source;
    private final ObjectMapper mapper;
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
            var item = source.readWorkflowSnapshot(ref);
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

    private static boolean workflowData(Map<String, Object> data) {
        return data != null && (ACTION.equals(data.get("action")) || data.containsKey("workflowId")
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
