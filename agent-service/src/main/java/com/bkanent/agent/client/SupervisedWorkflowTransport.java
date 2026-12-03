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
import java.util.UUID;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/** Blocking official message/send, isolated from Card discovery and the ordinary model client. */
@Component
public class SupervisedWorkflowTransport {
    private static final String VERSION = "1.0";
    private static final String LISTING = "listing-agent";
    private static final String MARKETING = "marketing-agent";
    private static final String WRITE = "marketing.draft.write.own";
    private static final String REVIEW = "marketing.draft.review.own";
    // KI-321: keep each exchange below the 30-second Auth freshness window and the 60-second claim fence.
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(3);
    private static final Duration RESPONSE_TIMEOUT = Duration.ofSeconds(10);
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}");

    private final ObjectMapper mapper;
    private final AgentAuthorizationProperties authorization;
    private final URI listingUri;
    private final URI marketingUri;
    private final ClientFactory clients;
    private final WorkflowContractRegistry contracts = new WorkflowContractRegistry();

    @Autowired
    public SupervisedWorkflowTransport(ObjectMapper mapper, AgentAuthorizationProperties authorization,
            A2aBeaconAuthentication beacon,
            @Value("${agent.supervised-workflow.listing-uri:}") String listingUri,
            @Value("${agent.supervised-workflow.marketing-uri:}") String marketingUri) {
        this(mapper, authorization, listingUri, marketingUri, officialClients(beacon));
    }

    SupervisedWorkflowTransport(ObjectMapper mapper, AgentAuthorizationProperties authorization,
            String listingUri, String marketingUri, ClientFactory clients) {
        this.mapper = mapper;
        this.authorization = authorization;
        this.listingUri = pinnedUri(listingUri);
        this.marketingUri = pinnedUri(marketingUri);
        this.clients = clients;
    }

    /** Configuration only; this never performs discovery or probes either provider. */
    public boolean configured() {
        return authorization.isEnabled() && listingUri != null && marketingUri != null && hostnameVerificationEnabled();
    }

    /** Each call uses a fresh physical SDK task supplied by the caller, even for continuations. */
    public JsonNode exchange(String targetAgent, String operation, String sdkTaskId, String sdkContextId, JsonNode envelope) {
        requireId(sdkTaskId);
        requireId(sdkContextId);
        if (envelope == null || !envelope.isObject()) throw new IllegalArgumentException("Workflow envelope is required");
        JsonNode outbound = envelope.deepCopy();
        String action = outbound.path("action").asText();
        String kind = outbound.path("kind").asText();
        Route route = requireRoute(targetAgent, action, kind, operation);
        contracts.validateOutbound(targetAgent, action, VERSION, outbound);
        if (!configured()) throw new TransportException();

        var entry = AgentAuthorizationScope.current();
        if (entry == null) throw new AuthzException(AuthzErrorCode.AUTHENTICATION_REQUIRED);
        requireScope(entry, operation, sdkContextId, outbound);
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
                requireScope(entry, operation, sdkContextId, outbound);
                return BeaconA2aHttpClient.Identity.versioned(route.audience(), session.context(), session.freshness(),
                        operation, authorization.getCallerService(), authorization.getKeyId(), authorization.signingKey());
            }, () -> responseTimeout(Math.min(leaseDeadline, session.effectiveDeadlineEpochSecond())))
                    .sendMessage(rpcId, params);
        } catch (A2AServerException unavailable) {
            // SDK exceptions may contain arbitrary response bodies. Do not propagate the cause.
            throw new TransportException();
        }
        requireScope(entry, operation, sdkContextId, outbound);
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

    private static void requireScope(AgentAuthorizationScope.Entry entry, String operation, String contextId, JsonNode outbound) {
        if (AgentAuthorizationScope.current() != entry) throw new AuthzException(AuthzErrorCode.AUTHENTICATION_REQUIRED);
        entry.requireRunAssociation();
        var session = entry.session();
        var context = session.context();
        if (!contextId.equals(context.sessionId()) || !outbound.path("workflowId").textValue().equals(context.runId())) {
            throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        }
        session.requirePermission(operation);
        if (!context.allowedOperations().contains(operation)) throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
    }

    private Route requireRoute(String target, String action, String kind, String operation) {
        if (LISTING.equals(target) && "listing.snapshot.read".equals(action) && "REQUEST".equals(kind)
                && "listing.read".equals(operation)) {
            return new Route(listingUri, "listing-master-service");
        }
        if (MARKETING.equals(target) && ("REQUEST".equals(kind) || "RESUME_HUMAN".equals(kind) || "RESUME_DOMAIN".equals(kind))) {
            boolean save = "marketing.draft.save".equals(action) && !"RESUME_HUMAN".equals(kind) && WRITE.equals(operation);
            boolean submit = "marketing.draft.submit".equals(action)
                    && ("REQUEST".equals(kind) ? WRITE : REVIEW).equals(operation);
            if (save || submit) return new Route(marketingUri, "marketing-content-service");
        }
        throw new IllegalArgumentException("Unsupported supervised workflow operation");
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
            contracts.validateResponse(target, action, VERSION, outbound, envelope);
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
