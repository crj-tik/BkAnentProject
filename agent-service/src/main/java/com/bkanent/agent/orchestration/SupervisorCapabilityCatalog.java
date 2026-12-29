package com.bkanent.agent.orchestration;

import com.bkanent.agent.mcp.AgentMcpClient;
import com.bkanent.agent.mcp.model.AgentMcpToolDescriptor;
import com.bkanent.agent.registry.AgentRegistry;
import com.bkanent.agent.registry.RegisteredAgentDescriptor;
import com.bkanent.agent.service.A2aExecutionService;
import com.bkanent.agent.service.AgentPermissionService;
import com.bkanent.agent.authorization.AgentAuthorizationScope;
import com.bkanent.agent.mcp.AgentMcpAuthorizationInvocation;
import com.bkanent.agent.mcp.AgentMcpAuthorizationScope;
import com.bkanent.common.agent.AgentTaskInvokeRequest;
import com.bkanent.common.agent.CapabilityId;
import com.bkanent.common.agent.SkillPublication;
import com.bkanent.common.agent.SkillSelection;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.json.JsonWriteFeature;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.cfg.JsonNodeFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;

@Component
public class SupervisorCapabilityCatalog {
    // A persisted version must not depend on application-wide JSON formatting or inclusion settings.
    private static final ObjectMapper CONTRACT_JSON = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY,
                    DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .enable(JsonNodeFeature.WRITE_PROPERTIES_SORTED)
            .enable(JsonWriteFeature.ESCAPE_NON_ASCII)
            .build();
    private static final String A2A_SCHEMA = """
            {"type":"object","properties":{"instruction":{"type":"string","minLength":1},
             "context":{"type":"object"},"skill":{"type":"object","description":"可选的下游本地技能，只使用此 Agent Card 发布映射中的 name/version；不是能力 ID 或父技能。未明确需要时省略。","properties":{
              "name":{"type":"string"},"version":{"type":"string","description":"仅填已发布版本，不确定时省略"}},"required":["name"],"additionalProperties":false}},
             "required":["instruction"],"additionalProperties":false}
            """;
    private static final String PLATFORM_A2A_SCHEMA = A2A_SCHEMA
            .replace("\"context\":{\"type\":\"object\"}",
                    "\"platformCapability\":{\"type\":\"string\",\"enum\":[\"analytics\",\"review\",\"knowledge\"]},\"context\":{\"type\":\"object\"}")
            .replace("\"required\":[\"instruction\"]", "\"required\":[\"instruction\",\"platformCapability\"]");
    private static final class ComparisonContracts {
        static final com.bkanent.common.a2a.workflow.WorkflowContractRegistry REGISTRY =
                new com.bkanent.common.a2a.workflow.WorkflowContractRegistry();
    }
    private final AgentRegistry agents;
    private final AgentMcpClient mcp;
    private final AgentPermissionService permissions;
    private final A2aExecutionService execution;
    private final ToolCallbackProvider local;
    private final ObjectMapper mapper;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private SupervisorRecommendationService recommendations;

    public SupervisorCapabilityCatalog(AgentRegistry agents, AgentMcpClient mcp, AgentPermissionService permissions,
                                       A2aExecutionService execution,
                                       @Qualifier("localToolCallbackProvider") ToolCallbackProvider local, ObjectMapper mapper) {
        this.agents = agents; this.mcp = mcp; this.permissions = permissions;
        this.execution = execution; this.local = local; this.mapper = mapper;
    }

    public Map<String, SupervisorCapability> snapshot(String userId, boolean allowMcp) {
        Map<String, SupervisorCapability> result = new LinkedHashMap<>();
        for (RegisteredAgentDescriptor descriptor : agents.listDescriptors()) {
            if (descriptor.agentCard() == null || !permissions.canInvokeChildAgent(userId, descriptor)) continue;
            String id = CapabilityId.a2a(descriptor.agentId()).value();
            var card = descriptor.agentCard();
            String description = card.description() + "\nTarget: " + descriptor.agentId() + "\nSkills: " + card.skillDescriptors()
                    + "\nExplicit skill publication: " + modelExtensions(card.capabilities().getOrDefault("extensions", List.of()));
            var comparison = comparisonBindings(descriptor);
            if (!comparison.isEmpty()) description += "\n可按 describeComparisonContract 单独查看已登记动作的请求或结果结构，不执行业务。";
            if(recommendationReady(descriptor,comparison))description+="\nprepareRecommendation 只接收本轮确认的临时条件；正式买方使用原授权匹配工作，不填客户来源。";
            if("listing-agent".equals(descriptor.agentId()))description+="\nlisting-comparison 明确 context.listingRefs 及原版本创建，或明确 context.reportId 只读本人历史，不可混填；comparisonPurpose 可选 CREATE/READ 且必须吻合。";
            boolean historyReady=comparisonReady(descriptor,comparison,SupervisorRecommendationService.READ);
            if(historyReady)description+="\nreadComparisonReport 按真实 reportId 只读取本人获权的原 Listing 报告。";
            var callback = callback(id, description, com.bkanent.common.agent.PlatformCapability.AGENT_ID.equals(descriptor.agentId())
                    ? PLATFORM_A2A_SCHEMA : listingSchema(comparison,recommendationReady(descriptor,comparison),historyReady), (arguments, context) ->
                    invokeAgent(descriptor.agentId(), arguments, context));
            add(result, new SupervisorCapability(id, "a2a", descriptor.agentId(), card.version(), callback));
        }
        if (allowMcp) for (var tool : mcp.listTools()) {
            String id = CapabilityId.mcp(tool.serverName(), tool.toolName()).value();
            boolean permitted = permissions.versionedAuthorizationEnabled()
                    ? (permissions.canInvokeMcpTool(userId, tool.serverName(), tool.toolName())
                            && mcp.supportsUserDelegation(tool.serverName())
                            && permissions.mcpTargetAudience(tool.serverName()) != null)
                            || publicMcpCapabilityVisible(userId, id)
                    : permissions.canUseMcpTools(userId)
                    && permissions.canReadMcpServer(userId, tool.serverName());
            if (!permitted) continue;
            add(result, new SupervisorCapability(id, "mcp", tool.serverName(), mcpVersion(tool),
                    callback(id, tool.description() == null ? tool.toolName() : tool.description(), tool.inputSchema(),
                            (arguments, context) -> {
                                String actor = executionActor(context);
                                if (permissions.versionedAuthorizationEnabled()) {
                                    var entry = AgentAuthorizationScope.current();
                                    if (entry == null) throw new com.bkanent.common.authz.AuthzException(
                                            com.bkanent.common.authz.AuthzErrorCode.AUTHENTICATION_REQUIRED);
                                    entry.requireRunAssociation();
                                    boolean delegated = permissions.canInvokeMcpTool(actor, tool.serverName(), tool.toolName())
                                            && mcp.supportsUserDelegation(tool.serverName())
                                            && permissions.mcpTargetAudience(tool.serverName()) != null;
                                    boolean publicData = !delegated && permissions.isPublicMcpCapability(id);
                                    if (!delegated && !publicData) throw new IllegalStateException("CAPABILITY_PERMISSION_DENIED");
                                    String operation = delegated
                                            ? permissions.mcpToolPermissionCode(tool.serverName(), tool.toolName()) : null;
                                    String audience = delegated ? permissions.mcpTargetAudience(tool.serverName()) : null;
                                    try (AutoCloseable scope = AgentMcpAuthorizationScope.open(
                                            new AgentMcpAuthorizationInvocation(entry, tool.serverName(), tool.toolName(),
                                                    delegated, publicData, audience, operation))) {
                                        return json(mcp.callTool(tool.serverName(), tool.toolName(), arguments));
                                    } catch (RuntimeException failure) {
                                        throw failure;
                                    } catch (Exception failure) {
                                        throw new IllegalStateException("MCP authorization scope cleanup failed", failure);
                                    }
                                }
                                if (!permissions.canUseMcpTools(actor)
                                        || !permissions.canReadMcpServer(actor, tool.serverName())) {
                                    throw new IllegalStateException("CAPABILITY_PERMISSION_DENIED");
                                }
                                return json(mcp.callTool(tool.serverName(), tool.toolName(), arguments));
                            })));
        }
        for (ToolCallback tool : local.getToolCallbacks()) {
            boolean permitted = permissions.versionedAuthorizationEnabled()
                    ? permissions.canUseLocalTool(userId, tool.getToolDefinition().name())
                    : permissions.canUseLocalTools(userId);
            if (!permitted) continue;
            String id = CapabilityId.local(tool.getToolDefinition().name()).value();
            ToolCallback aliased = new ToolCallback() {
                public ToolDefinition getToolDefinition() { return ToolDefinition.builder().name(alias(id))
                        .description(tool.getToolDefinition().description()).inputSchema(tool.getToolDefinition().inputSchema()).build(); }
                public String call(String input) { throw new IllegalStateException("authenticated tool context required"); }
                public String call(String input, ToolContext context) {
                    String actor = required(context.getContext(), "userId");
                    boolean stillPermitted = permissions.versionedAuthorizationEnabled()
                            ? permissions.canUseLocalTool(actor, tool.getToolDefinition().name())
                            : permissions.canUseLocalTools(actor);
                    if (!stillPermitted) throw new IllegalStateException("CAPABILITY_PERMISSION_DENIED");
                    return tool.call(input, context);
                }
            };
            add(result, new SupervisorCapability(id, "local", tool.getToolDefinition().name(), "1", aliased));
        }
        return Map.copyOf(result);
    }

    private Map<String, String> comparisonBindings(RegisteredAgentDescriptor descriptor) {
        if (!"listing-agent".equals(descriptor.agentId()) || descriptor.agentCard() == null) return Map.of();
        var extensions = descriptor.agentCard().capabilities().get("extensions");
        if (!(extensions instanceof List<?> list)) return Map.of();
        Map<String, String> matched = new java.util.TreeMap<>();
        boolean seen = false;
        for (var value : list) {
            if (!(value instanceof Map<?,?> item)
                    || !com.bkanent.common.a2a.workflow.WorkflowContractRegistry.COMPARISON_EXTENSION.equals(item.get("uri"))) continue;
            if (seen || !(item.get("params") instanceof Map<?,?> params)
                    || !("CONTRACT_ONLY".equals(params.get("availability"))||"PARTIAL".equals(params.get("availability"))) || !(params.get("fingerprints") instanceof Map<?,?> bindings))
                return Map.of();
            seen = true;
            for (var row : bindings.entrySet()) {
                if (!(row.getKey() instanceof String action) || !ComparisonContracts.REGISTRY.isComparisonAction(action)) continue;
                String digest = ComparisonContracts.REGISTRY.fingerprint("listing-agent", action, "1.0");
                if (digest.equals(row.getValue())) matched.put(action, digest);
            }
        }
        return matched;
    }

    private boolean recommendationReady(RegisteredAgentDescriptor descriptor,Map<String,String> bindings){
        return comparisonReady(descriptor,bindings,SupervisorRecommendationService.ACTION);
    }
    private boolean comparisonReady(RegisteredAgentDescriptor descriptor,Map<String,String> bindings,String action){
        if(recommendations==null||!bindings.containsKey(action))return false;
        var entries=descriptor.agentCard().capabilities().get("extensions");
        if(!(entries instanceof List<?> list))return false;
        for(var row:list)if(row instanceof Map<?,?> ext
                &&com.bkanent.common.a2a.workflow.WorkflowContractRegistry.COMPARISON_EXTENSION.equals(ext.get("uri"))
                &&ext.get("params") instanceof Map<?,?> params&&"PARTIAL".equals(params.get("availability"))
                &&params.get("readyActions") instanceof List<?> ready&&ready.contains(action))return true;
        return false;
    }
    private String listingSchema(Map<String, String> bindings,boolean ready,boolean historyReady) {
        if (bindings.isEmpty()) return A2A_SCHEMA;
        var schema = mapper.createObjectNode().put("type", "object");
        var variants = schema.putArray("oneOf").add(uncheckedSchema());
        var describe = variants.addObject().put("type", "object").put("additionalProperties", false);
        describe.putArray("required").add("describeComparisonContract").add("direction");
        var props = describe.putObject("properties");
        props.putObject("describeComparisonContract").put("type", "string").set("enum", mapper.valueToTree(bindings.keySet()));
        props.putObject("direction").putArray("enum").add("request").add("result");
        if(historyReady){
            var history=variants.addObject().put("type","object").put("additionalProperties",false);
            history.putArray("required").add("readComparisonReport");
            history.putObject("properties").putObject("readComparisonReport").put("type","string").put("minLength",1).put("maxLength",128);
        }
        if(ready){
            var prepare=variants.addObject().put("type","object").put("additionalProperties",false);
            prepare.putArray("required").add("prepareRecommendation");
            // 只暴露临时条件，不把私有客户回执作为模型可填写的参数。
            var published=ComparisonContracts.REGISTRY.comparisonActionSchema(SupervisorRecommendationService.ACTION,"request");
            var defs=schema.putObject("$defs");
            for(String key:List.of("matching.PositiveDecimal","matching.ExactLayout","matching.PreferredArea","matching.EffectiveCriteria")){
                var definition=published.path("$defs").path(key).deepCopy();
                if(definition.isObject())defs.set(key,definition);
            }
            var actual=(com.fasterxml.jackson.databind.node.ObjectNode)defs.get("matching.EffectiveCriteria");
            ((com.fasterxml.jackson.databind.node.ObjectNode)actual.get("properties")).remove("provenanceRefs");
            prepare.putObject("properties").putObject("prepareRecommendation").put("$ref","#/$defs/matching.EffectiveCriteria");
        }
        return schema.toString();
    }

    private JsonNode uncheckedSchema() {
        try { return mapper.readTree(A2A_SCHEMA); }
        catch (JsonProcessingException invalid) { throw new IllegalStateException(invalid); }
    }

    private String describeComparison(Map<String, Object> args, RegisteredAgentDescriptor descriptor) {
        var bindings = comparisonBindings(descriptor);
        if (!args.keySet().equals(java.util.Set.of("describeComparisonContract", "direction"))
                || !(args.get("describeComparisonContract") instanceof String action) || !bindings.containsKey(action)
                || !(args.get("direction") instanceof String direction))
            throw new IllegalArgumentException("COMPARISON_CONTRACT_NOT_PUBLISHED");
        return json(Map.of("action", action, "contractVersion", "1.0", "availability", recommendationReady(descriptor,bindings)&&SupervisorRecommendationService.ACTION.equals(action)?"READY":"CONTRACT_ONLY",
                "fingerprint", bindings.get(action), "direction", direction,
                "envelopeSchemaId", com.bkanent.common.a2a.workflow.WorkflowContractRegistry.SUPERVISED_ENVELOPE_SCHEMA_ID,
                "schema", ComparisonContracts.REGISTRY.comparisonActionSchema(action, direction)));
    }

    private static Object modelExtensions(Object extensions) {
        if (!(extensions instanceof List<?> items)) return extensions;
        // 只读契约不是可调用的技能，不把完整结构契约注入每次无关的对话。
        return items.stream().filter(item -> !(item instanceof Map<?, ?> entry)
                || !com.bkanent.common.a2a.workflow.WorkflowContractRegistry.COMPARISON_EXTENSION.equals(entry.get("uri")))
                .toList();
    }

    private static String mcpVersion(AgentMcpToolDescriptor tool) {
        try {
            // Fixed tuple [input, output]; only an absent SDK output becomes JSON null, never {}.
            var contract = CONTRACT_JSON.createArrayNode().add(schemaObject(tool.inputSchema()));
            if (tool.outputSchema() == null) contract.addNull();
            else contract.add(schemaObject(tool.outputSchema()));
            // KI-286: no legacy raw input can attest to the output that was approved.
            return "mcp-contract-v1:" + digest(CONTRACT_JSON.writeValueAsString(contract));
        } catch (JsonProcessingException exception) {
            throw new IllegalArgumentException("MCP_SCHEMA_INVALID", exception);
        }
    }

    private static JsonNode schemaObject(String schema) throws JsonProcessingException {
        JsonNode node = schema == null ? null : CONTRACT_JSON.readTree(schema);
        if (node == null || !node.isObject()) throw new IllegalArgumentException("MCP_SCHEMA_INVALID");
        return node;
    }

    private String invokeAgent(String agentId, Map<String, Object> arguments, Map<String, Object> context) {
        var descriptor = agents.getByAgentId(agentId).orElseThrow(() -> new IllegalStateException("CAPABILITY_UNAVAILABLE"));
        String actor = required(context, "userId");
        if (!permissions.canInvokeChildAgent(actor, descriptor)) throw new IllegalStateException("CAPABILITY_PERMISSION_DENIED");
        String runId = required(context, "runId"), callId = required(context, "callId");
        // 读取契约只用本地受管副本，确认当前 Agent Card 同版后返回，不形成领域调用。
        if (arguments.containsKey("describeComparisonContract")) return describeComparison(arguments, descriptor);
        if(arguments.containsKey("readComparisonReport")){
            validateHistoryArguments(descriptor,arguments);
            return json(recommendations.readReport(mapper.valueToTree(arguments.get("readComparisonReport")),runId,required(context,"sessionId"),callId,actor));
        }
        if(arguments.containsKey("prepareRecommendation")){
            validateRecommendationArguments(descriptor,arguments);
            return json(recommendations.temporary(mapper.valueToTree(arguments.get("prepareRecommendation")),runId,
                    required(context,"sessionId"),callId,actor,required(context,"traceId")));
        }
        Object exportValue = context.get("durableMemoryExport");
        if (exportValue != null && !(exportValue instanceof com.bkanent.common.agent.DurableMemoryExportDirective)) {
            throw new IllegalStateException("MEMORY_EXPORT_DIRECTIVE_INVALID");
        }
        Map<String, Object> structured = new LinkedHashMap<>();
        if (arguments.get("context") instanceof Map<?, ?> raw) raw.forEach((key, value) -> structured.put(String.valueOf(key), value));
        if (com.bkanent.common.agent.PlatformCapability.AGENT_ID.equals(agentId)) {
            structured.put(com.bkanent.common.agent.PlatformCapability.KEY,
                    com.bkanent.common.agent.PlatformCapability.require(arguments.get(com.bkanent.common.agent.PlatformCapability.KEY)));
        }
        structured.put("userId", actor);
        structured.put("parentSkill", context.getOrDefault("parentSkill", Map.of()));
        SkillSelection skill = resolveChildSkill(descriptor, arguments.get("skill"));
        String childId = "call-" + digest(runId + "\u0000" + callId);
        var request = new AgentTaskInvokeRequest(required(context, "sessionId"), childId, runId,
                required(context, "traceId"), "supervisor-agent", agentId, null, null,
                (String) arguments.get("instruction"), structured, List.of(), List.of(), "json", callId,
                Boolean.TRUE.equals(context.get("stream")), skill,
                (com.bkanent.common.agent.DurableMemoryExportDirective) exportValue);
        Map<String, Object> metadata = Map.of("capabilityId", CapabilityId.a2a(agentId).value(), "callId", callId, "parentRunId", runId);
        if (context.get("acceptedTaskRecorder") instanceof java.util.function.Consumer<?> recorder) {
            @SuppressWarnings("unchecked") var accepted = (java.util.function.Consumer<com.bkanent.agent.client.AcceptedA2aTask>) recorder;
            return json(execution.execute(descriptor, request, "tool", metadata, accepted));
        }
        return json(execution.execute(descriptor, request, "tool", metadata));
    }

    /** Pure target-contract validation, before approval or claiming a potentially effectful call. */
    public void validateArguments(SupervisorCapability capability, Map<String, Object> arguments) {
        if (!"a2a".equals(capability.protocol())) return;
        var descriptor = agents.getByAgentId(capability.target()).orElseThrow(() -> new IllegalStateException("CAPABILITY_UNAVAILABLE"));
        if (com.bkanent.common.agent.PlatformCapability.AGENT_ID.equals(descriptor.agentId())) {
            com.bkanent.common.agent.PlatformCapability.require(arguments.get(com.bkanent.common.agent.PlatformCapability.KEY));
        }
        if (arguments.containsKey("describeComparisonContract")) {
            describeComparison(arguments, descriptor);
            return;
        }
        if(arguments.containsKey("readComparisonReport")){validateHistoryArguments(descriptor,arguments);return;}
        if(arguments.containsKey("prepareRecommendation")){
            validateRecommendationArguments(descriptor,arguments);return;
        }
        var selected=resolveChildSkill(descriptor,arguments.get("skill"));
        if("listing-agent".equals(descriptor.agentId())){
            Map<String,Object> context=arguments.get("context") instanceof Map<?,?> raw?
                mapper.convertValue(raw,new com.fasterxml.jackson.core.type.TypeReference<Map<String,Object>>(){}):Map.of();
            com.bkanent.agent.client.ListingComparisonPurpose.operation(selected,context);
        }
    }
    private void validateHistoryArguments(RegisteredAgentDescriptor descriptor,Map<String,Object> args){
        if(!comparisonReady(descriptor,comparisonBindings(descriptor),SupervisorRecommendationService.READ)
                ||!args.keySet().equals(java.util.Set.of("readComparisonReport")))throw new IllegalArgumentException("COMPARISON_READ_NOT_AVAILABLE");
        recommendations.validateRead(mapper.valueToTree(args.get("readComparisonReport")));
    }
    private void validateRecommendationArguments(RegisteredAgentDescriptor descriptor,Map<String,Object> args){
        if(!recommendationReady(descriptor,comparisonBindings(descriptor))
                ||!args.keySet().equals(java.util.Set.of("prepareRecommendation")))throw new IllegalArgumentException("RECOMMENDATION_NOT_AVAILABLE");
        recommendations.validateTemporary(mapper.valueToTree(args.get("prepareRecommendation")));
    }

    private SkillSelection resolveChildSkill(RegisteredAgentDescriptor descriptor, Object selected) {
        if (selected == null) return null;
        if (!(selected instanceof Map<?, ?> fields) || !(fields.get("name") instanceof String name)) throw new IllegalArgumentException("SKILL_POLICY_INVALID");
        Object extensions = descriptor.agentCard().capabilities().get("extensions");
        if (!(extensions instanceof List<?> entries)) throw new IllegalStateException("EXPLICIT_SKILL_UNSUPPORTED");
        for (Object entry : entries) {
            Map<?, ?> extension = mapper.convertValue(entry, Map.class);
            if (!SkillPublication.EXTENSION_URI.equals(extension.get("uri"))) continue;
            if (!(extension.get("params") instanceof Map<?, ?> params) || !"1".equals(params.get("contractVersion"))) continue;
            if (params.get("skills") instanceof List<?> publications) for (Object item : publications) {
                var publication = mapper.convertValue(item, SkillPublication.class);
                if (!publication.name().equals(name)) continue;
                if (fields.get("version") != null && !publication.version().equals(fields.get("version"))) throw new IllegalStateException("SKILL_VERSION_MISMATCH");
                if (descriptor.agentCard().skillDescriptors().stream().noneMatch(s -> publication.cardSkillId().equals(s.id()))) throw new IllegalStateException("SKILL_POLICY_INVALID");
                return publication.selection();
            }
            throw new IllegalArgumentException("SKILL_NOT_FOUND");
        }
        throw new IllegalStateException("EXPLICIT_SKILL_UNSUPPORTED");
    }

    private ToolCallback callback(String id, String description, String schema, BiFunction<Map<String, Object>, Map<String, Object>, String> function) {
        var definition = ToolDefinition.builder().name(alias(id)).description(description).inputSchema(schema).build();
        return new ToolCallback() {
            public ToolDefinition getToolDefinition() { return definition; }
            public String call(String input) { throw new IllegalStateException("authenticated tool context required"); }
            public String call(String input, ToolContext context) {
                try { return function.apply(mapper.readValue(input, new TypeReference<>() {}), context.getContext()); }
                catch (RuntimeException exception) { throw exception; }
                catch (Exception exception) { throw new IllegalArgumentException("TOOL_ARGUMENTS_INVALID", exception); }
            }
        };
    }

    private void add(Map<String, SupervisorCapability> result, SupervisorCapability capability) {
        if (result.putIfAbsent(capability.capabilityId(), capability) != null) throw new IllegalStateException("duplicate capability: " + capability.capabilityId());
    }
    public static String alias(String id) { return id.substring(0, id.indexOf(':')) + "_" + digest(id).substring(0, 24); }
    private static String digest(String text) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8))); }
        catch (Exception exception) { throw new IllegalStateException(exception); }
    }
    private String required(Map<String, Object> context, String name) {
        if (!(context.get(name) instanceof String value) || value.isBlank()) throw new IllegalStateException("missing authenticated " + name);
        return value;
    }
    private String executionActor(Map<String, Object> context) {
        if (!permissions.versionedAuthorizationEnabled()) return required(context, "userId");
        var entry = AgentAuthorizationScope.current();
        if (entry == null) throw new com.bkanent.common.authz.AuthzException(
                com.bkanent.common.authz.AuthzErrorCode.AUTHENTICATION_REQUIRED);
        String actor = entry.requireActor(null);
        Object claimed = context == null ? null : context.get("userId");
        if (claimed != null && !actor.equals(String.valueOf(claimed))) {
            throw new com.bkanent.common.authz.AuthzException(
                    com.bkanent.common.authz.AuthzErrorCode.AUTHENTICATION_FAILED);
        }
        return actor;
    }
    private boolean publicMcpCapabilityVisible(String userId, String capabilityId) {
        if (!permissions.isPublicMcpCapability(capabilityId)) return false;
        try {
            var entry = AgentAuthorizationScope.current();
            return entry != null && entry.requireActor(userId) != null;
        } catch (RuntimeException denied) {
            return false;
        }
    }
    private String json(Object value) {
        try { return mapper.writeValueAsString(value); } catch (Exception exception) { throw new IllegalStateException(exception); }
    }
}
