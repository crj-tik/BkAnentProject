package com.bkanent.marketing.draft;

import com.bkanent.common.a2a.A2aCredentialContext;
import com.bkanent.common.a2a.A2aInputException;
import com.bkanent.common.a2a.A2aTerminalAction;
import com.bkanent.common.authz.AuthzException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.a2a.server.agentexecution.RequestContext;
import io.a2a.spec.DataPart;
import io.a2a.spec.Message;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import com.bkanent.marketing.campaign.DepartmentPublicationHandler;

import java.util.Map;

/** The official SDK authenticates every physical exchange; domain state never relies on SDK task storage. */
@Component
public class MarketingDraftWorkflowHandler implements A2aTerminalAction {
    static final String AGENT = "marketing-agent";
    static final String VERSION = "1.0";
    static final String SAVE = "marketing.draft.save";
    static final String SUBMIT = "marketing.draft.submit";
    static final String SUBMIT_WITH_IMAGES = "marketing.draft.submit-with-images";
    static final String SUBMIT_WITH_LICENSED_IMAGES = "marketing.draft.submit-with-licensed-images";
    static final String REFRESH_IMAGES = "marketing.draft.refresh-images";
    static final String REPLACE_IMAGES = "marketing.draft.replace-images";
    static final String WRITE = "marketing.draft.write.own";
    static final String REVIEW = "marketing.draft.review.own";

    private final MarketingDraftWorkflowService workflow;
    private final ObjectMapper mapper;
    private final DepartmentPublicationHandler publication;

    public MarketingDraftWorkflowHandler(MarketingDraftWorkflowService workflow, ObjectMapper mapper) {
        this(workflow, mapper, (DepartmentPublicationHandler) null);
    }

    @Autowired
    public MarketingDraftWorkflowHandler(MarketingDraftWorkflowService workflow, ObjectMapper mapper,
                                          org.springframework.beans.factory.ObjectProvider<DepartmentPublicationHandler> publication) {
        this(workflow, mapper, publication.getIfAvailable());
    }

    private MarketingDraftWorkflowHandler(MarketingDraftWorkflowService workflow, ObjectMapper mapper,
                                          DepartmentPublicationHandler publication) {
        this.workflow = workflow;
        this.mapper = mapper;
        this.publication = publication;
    }

    @Override
    public JsonNode handle(RequestContext context) {
        if (publication != null) {
            JsonNode result = publication.handle(context);
            if (result != null) return result;
        }
        Message message = context.getMessage();
        if (message == null || message.getParts().stream().noneMatch(part -> part instanceof DataPart data
                && workflowData(data.getData()))) return null;
        if (message.getRole() != Message.Role.USER || message.getParts().size() != 1
                || !(message.getParts().get(0) instanceof DataPart data)) throw invalidRequest();
        JsonNode request = mapper.valueToTree(data.getData());
        try {
            return dispatch(request);
        } catch (AuthzException failure) {
            throw new A2aInputException(failure.code().name(), "Marketing workflow is not authorized");
        } catch (IllegalArgumentException failure) {
            throw invalidRequest();
        }
    }

    private JsonNode dispatch(JsonNode request) {
        String action = request.path("action").asText();
        String kind = request.path("kind").asText();
        boolean submit = SUBMIT.equals(action) || SUBMIT_WITH_IMAGES.equals(action) || SUBMIT_WITH_LICENSED_IMAGES.equals(action);
        boolean refresh = (REFRESH_IMAGES.equals(action) || REPLACE_IMAGES.equals(action)) && "REQUEST".equals(kind);
        if ((!SAVE.equals(action) && !submit && !refresh) || !VERSION.equals(request.path("contractVersion").asText())
                || !("REQUEST".equals(kind) || "RESUME_DOMAIN".equals(kind)
                || (submit && "RESUME_HUMAN".equals(kind)))) throw invalidRequest();
        String operation = submit && !"REQUEST".equals(kind) ? REVIEW : WRITE;
        var lease = A2aCredentialContext.required();
        Runnable reauthorize = () -> {
            if (!operation.equals(lease.requireDelegatedOperation())) {
                throw new A2aInputException("PERMISSION_DENIED", "Marketing workflow is not authorized");
            }
        };
        reauthorize.run();
        var auth = lease.authorizationContext();
        // The signed parent is addressed to agent-service; the verified binding, not the parent, is addressed to Marketing.
        if (auth.runId() == null || auth.sessionId() == null) {
            throw new A2aInputException("PERMISSION_DENIED", "Marketing workflow is not authorized");
        }
        var actor = new MarketingDraftWorkflowService.Actor(Long.parseLong(auth.actorId()), auth.runId(), auth.sessionId());
        return refresh ? workflow.applyImageRefresh(request, actor, reauthorize) : workflow.apply(request, actor, reauthorize);
    }

    private static boolean workflowData(Map<String, Object> data) {
        return data != null && (SAVE.equals(data.get("action")) || SUBMIT.equals(data.get("action"))
                || SUBMIT_WITH_IMAGES.equals(data.get("action")) || data.containsKey("workflowId") || data.containsKey("contractVersion")
                && (data.containsKey("action") || data.containsKey("kind")));
    }

    private static A2aInputException invalidRequest() {
        return new A2aInputException("INVALID_WORKFLOW_REQUEST", "Invalid Marketing workflow request");
    }
}
