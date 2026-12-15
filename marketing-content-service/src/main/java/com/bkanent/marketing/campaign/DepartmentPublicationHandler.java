package com.bkanent.marketing.campaign;

import com.bkanent.common.a2a.A2aCredentialContext;
import com.bkanent.common.a2a.A2aInputException;
import com.bkanent.common.a2a.A2aTerminalAction;
import com.bkanent.common.authz.AuthzException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.a2a.server.agentexecution.RequestContext;
import io.a2a.spec.DataPart;
import io.a2a.spec.Message;
import org.springframework.stereotype.Component;

@Component
public class DepartmentPublicationHandler implements A2aTerminalAction {
    private final DepartmentPublicationWorkflow publication;
    private final ObjectMapper json;

    public DepartmentPublicationHandler(DepartmentPublicationWorkflow publication, ObjectMapper json) {
        this.publication = publication;
        this.json = json;
    }

    @Override
    public JsonNode handle(RequestContext context) {
        var message = context.getMessage();
        if (message == null || message.getParts().stream().noneMatch(part -> part instanceof DataPart data
                && data.getData() != null && publicationAction(data.getData().get("action")))) {
            return null;
        }
        if (message.getRole() != Message.Role.USER || message.getParts().size() != 1
                || !(message.getParts().get(0) instanceof DataPart data)) throw invalid();
        JsonNode request = json.valueToTree(data.getData());
        String kind = request.path("kind").asText();
        String action = request.path("action").asText();
        try {
            var lease = A2aCredentialContext.required();
            Runnable reauthorize = () -> {
                String operation = lease.requireDelegatedOperation();
                boolean allowed = switch (action) {
                    case DepartmentPublicationWorkflow.ACTION -> ("REQUEST".equals(kind) && CampaignAuthorizationService.PLAN_PREPARE.equals(operation))
                            || ("RESUME_HUMAN".equals(kind) && CampaignAuthorizationService.PLAN_CONFIRM.equals(operation));
                    case DepartmentPublicationWorkflow.MARK, DepartmentPublicationWorkflow.VERIFY -> "REQUEST".equals(kind)
                            && (CampaignAuthorizationService.PLAN_CONFIRM.equals(operation) || "marketing.campaign.publish.manage".equals(operation));
                    case DepartmentPublicationWorkflow.RESEND -> ("REQUEST".equals(kind) || "RESUME_HUMAN".equals(kind))
                            && CampaignAuthorizationService.PLAN_CONFIRM.equals(operation);
                    default -> false;
                };
                if (!allowed) throw denied();
            };
            reauthorize.run();
            var auth = lease.authorizationContext();
            Long department = auth.departmentId();
            if (department == null || auth.runId() == null || auth.sessionId() == null) throw denied();
            return publication.apply(request, Long.parseLong(auth.actorId()), department,
                    auth.runId(), auth.sessionId(), auth.companyId(), reauthorize);
        } catch (CampaignDomainException failure) {
            throw new A2aInputException(failure.code().name(), "Publication operation was not accepted");
        } catch (AuthzException failure) {
            throw denied();
        } catch (IllegalArgumentException failure) {
            throw invalid();
        }
    }

    private static boolean publicationAction(Object value) {
        return DepartmentPublicationWorkflow.ACTION.equals(value) || DepartmentPublicationWorkflow.MARK.equals(value)
                || DepartmentPublicationWorkflow.VERIFY.equals(value) || DepartmentPublicationWorkflow.RESEND.equals(value);
    }

    private static A2aInputException denied() {
        return new A2aInputException("PERMISSION_DENIED", "Department publication is not authorized");
    }

    private static A2aInputException invalid() {
        return new A2aInputException("INVALID_PUBLICATION_REQUEST", "Invalid department publication request");
    }
}
