package com.bkanent.agent.orchestration;

import com.bkanent.agent.model.distributed.SupervisorTaskRequest;
import com.bkanent.common.skill.runtime.SkillExecutionSnapshot;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;
import java.util.TreeMap;

/** Durable lease and invocation facts. An uncertain execution is never automatically resent. */
@Component
public class OrchestrationStore {
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    public OrchestrationStore(JdbcTemplate jdbc, ObjectMapper mapper) { this.jdbc = jdbc; this.mapper = mapper; }

    private com.bkanent.agent.workflow.AgentHrScopeAdmission hrAdmission;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void bindHrScopeAdmission(com.bkanent.agent.workflow.AgentHrScopeAdmission scope){hrAdmission=scope;}

    public void register(String runId,SupervisorTaskRequest request){
        var guard=hrAdmission;
        if(guard==null){insertOriginal(runId,request);return;}
        guard.create(com.bkanent.agent.workflow.AgentHrScopeAdmission.Kind.ROOT,runId,request.userId(),()->{
            insertOriginal(runId,request);return null;
        });
    }

    private void insertOriginal(String runId, SupervisorTaskRequest request) {
        try { jdbc.update("INSERT INTO agent_orchestration_run(run_id,user_id,request_json,lease_until_ms) VALUES (?,?,?,0)",
                runId, request.userId(), json(request)); }
        catch (DuplicateKeyException exception) { assertOriginalRequest(runId, request); }
    }

    public void assertOriginalRequest(String runId, SupervisorTaskRequest request) {
        assertOwner(runId, request.userId());
        assertSameRequest(originalRequest(runId), request);
    }

    public void assertSameRequest(SupervisorTaskRequest original, SupervisorTaskRequest supplied) {
        if (original == null || supplied == null
                || !java.util.Objects.equals(original.sessionId(), supplied.sessionId())
                || !executionHash(original).equals(executionHash(supplied))) {
            throw new IllegalStateException("RUN_REQUEST_ID_CONFLICT");
        }
    }

    /** Shared business-input hash; trace and delivery mode stay transport-only. */
    public String executionHash(SupervisorTaskRequest request) {
        ObjectNode value = mapper.valueToTree(request);
        value.remove(java.util.List.of("traceId", "stream"));
        Map<String, Object> context = new java.util.LinkedHashMap<>(
                com.bkanent.agent.security.AgentRagContextPolicy.normalize(request.context()) == null
                        ? Map.of() : com.bkanent.agent.security.AgentRagContextPolicy.normalize(request.context()));
        context.remove("userId"); // The persistent user_id, not ordinary context, is the identity source.
        value.set("context", mapper.valueToTree(context));
        value.put("allowMcp", request.allowMcp() == null || request.allowMcp());
        return hash(json(value));
    }

    /** Only persistent run rows establish candidate audit scopes; Memory verifies the session owner. */
    public java.util.List<RunScope> ownedRunScopes(String actorId) {
        return jdbc.query("SELECT run_id,request_json FROM agent_orchestration_run WHERE user_id=?",
                (result, row) -> {
                    try {
                        SupervisorTaskRequest request = read(result.getString("request_json"), SupervisorTaskRequest.class);
                        if (!actorId.equals(request.userId()) || request.sessionId() == null || request.sessionId().isBlank()) return null;
                        return new RunScope(result.getString("run_id"), request.sessionId());
                    } catch (RuntimeException invalidLegacyRequest) { return null; }
                }, actorId).stream().filter(java.util.Objects::nonNull).toList();
    }

    public record RunScope(String runId, String sessionId) { }

    public String existingSession(String runId, String actorId) {
        var rows = jdbc.queryForList("SELECT user_id,request_json FROM agent_orchestration_run WHERE run_id=?", runId);
        if (rows.isEmpty()) return null;
        var row = rows.get(0);
        if (actorId == null || !actorId.equals(row.get("user_id"))) throw new IllegalStateException("CONTINUATION_OWNER_MISMATCH");
        return read(String.valueOf(row.get("request_json")), SupervisorTaskRequest.class).sessionId();
    }

    public void assertOwner(String runId, String owner) {
        String actual = jdbc.queryForObject("SELECT user_id FROM agent_orchestration_run WHERE run_id=?", String.class, runId);
        if (owner == null || !owner.equals(actual)) throw new IllegalStateException("CONTINUATION_OWNER_MISMATCH");
    }
    public SupervisorTaskRequest originalRequest(String runId) {
        return read(jdbc.queryForObject("SELECT request_json FROM agent_orchestration_run WHERE run_id=?", String.class, runId), SupervisorTaskRequest.class);
    }
    public boolean lease(String runId, String token, long durationMs) {
        long now = System.currentTimeMillis();
        return jdbc.update("UPDATE agent_orchestration_run SET lease_owner=?,lease_until_ms=? WHERE run_id=? AND (lease_owner IS NULL OR lease_until_ms<?)",
                token, now + durationMs, runId, now) == 1;
    }
    public void renew(String runId, String token, long durationMs) {
        if (jdbc.update("UPDATE agent_orchestration_run SET lease_until_ms=? WHERE run_id=? AND lease_owner=?",
                System.currentTimeMillis() + durationMs, runId, token) != 1) throw new IllegalStateException("run lease lost");
    }
    public void release(String runId, String token) {
        jdbc.update("UPDATE agent_orchestration_run SET lease_owner=NULL,lease_until_ms=0 WHERE run_id=? AND lease_owner=?", runId, token);
    }
    public void assertActive(String runId, String token) {
        var rows = jdbc.queryForList("SELECT lease_owner,lease_until_ms,cancel_requested FROM agent_orchestration_run WHERE run_id=?", runId);
        if (rows.isEmpty()) throw new IllegalStateException("RUN_NOT_FOUND");
        var row = rows.get(0);
        if (((Number) row.get("cancel_requested")).intValue() != 0) throw new IllegalStateException("RUN_CANCELLED");
        if (token == null || !token.equals(row.get("lease_owner"))
                || ((Number) row.get("lease_until_ms")).longValue() < System.currentTimeMillis()) throw new IllegalStateException("RUN_LEASE_LOST");
    }
    public void cancel(String runId, String userId) {
        assertOwner(runId, userId);
        jdbc.update("UPDATE agent_orchestration_run SET cancel_requested=1 WHERE run_id=?", runId);
    }
    public java.util.List<Invocation> invocations(String runId) {
        return jdbc.query("SELECT call_id FROM agent_tool_invocation WHERE run_id=? ORDER BY updated_at_ms,call_id",
                (result, row) -> result.getString(1), runId).stream().map(id -> find(runId, id)).toList();
    }
    public void executionMetadata(String runId, String callId, Object metadata) {
        jdbc.update("UPDATE agent_tool_invocation SET execution_metadata_json=? WHERE run_id=? AND call_id=?", json(metadata), runId, callId);
    }
    public Invocation prepare(String runId, String callId, String capabilityId, String arguments) {
        String hash = hash(arguments);
        try { jdbc.update("INSERT INTO agent_tool_invocation(run_id,call_id,capability_id,arguments_hash,arguments_json,status,updated_at_ms) VALUES (?,?,?,?,?,'PENDING',?)",
                runId, callId, capabilityId, hash, canonical(arguments), System.currentTimeMillis()); }
        catch (DuplicateKeyException exception) { /* Existing call fact is checked below. */ }
        Invocation existing = find(runId, callId);
        if (!capabilityId.equals(existing.capabilityId()) || !hash.equals(existing.argumentsHash()))
            throw new IllegalStateException("TOOL_CALL_ID_CONFLICT");
        return existing;
    }
    public Invocation find(String runId, String callId) {
        var rows = jdbc.query("SELECT * FROM agent_tool_invocation WHERE run_id=? AND call_id=?", (result, row) ->
                new Invocation(runId, callId, result.getString("capability_id"), result.getString("arguments_hash"),
                        result.getString("status"), result.getString("result_json"), result.getString("remote_association_json"),
                        result.getString("execution_metadata_json"), result.getString("authorization_stop_json")), runId, callId);
        return rows.isEmpty() ? null : rows.get(0);
    }
    public boolean claim(String runId, String callId) {
        return jdbc.update("UPDATE agent_tool_invocation SET status='EXECUTING',updated_at_ms=? WHERE run_id=? AND call_id=? AND status='PENDING'",
                System.currentTimeMillis(), runId, callId) == 1;
    }
    /** An unsent call is terminal; a competing execution claim must win before any side effect. */
    public boolean reject(String runId, String callId, String result) {
        return jdbc.update("UPDATE agent_tool_invocation SET status='REJECTED',result_json=?,updated_at_ms=? WHERE run_id=? AND call_id=? AND status='PENDING'",
                result, System.currentTimeMillis(), runId, callId) == 1;
    }
    public void complete(String runId, String callId, String result) {
        jdbc.update("UPDATE agent_tool_invocation SET status='COMPLETED',result_json=?,updated_at_ms=? WHERE run_id=? AND call_id=?",
                result, System.currentTimeMillis(), runId, callId);
    }
    /** 原远端终态只提交到同一未决关联，活动 worker 或控制并发时不能改写已完成回执。 */
    public Invocation completeRemoteIfPending(String runId, String callId, String association, String result) {
        jdbc.update("UPDATE agent_tool_invocation SET status='COMPLETED',result_json=?,updated_at_ms=? WHERE run_id=? AND call_id=? AND remote_association_json=? AND status IN ('EXECUTING','OUTCOME_UNKNOWN')",
                result, System.currentTimeMillis(), runId, callId, association);
        return find(runId, callId);
    }
    /** The named read-only compatibility tool has no side effects; first terminal result wins (LR-22). */
    public Invocation completeKnowledgeRead(String runId, String callId, String result, Object metadata) {
        jdbc.update("UPDATE agent_tool_invocation SET status='COMPLETED',result_json=?,execution_metadata_json=?,updated_at_ms=? WHERE run_id=? AND call_id=? AND capability_id='local:milvusKnowledgeSearch' AND status IN ('EXECUTING','OUTCOME_UNKNOWN')",
                result, metadata == null ? null : json(metadata), System.currentTimeMillis(), runId, callId);
        return find(runId, callId);
    }
    public void unknown(String runId, String callId) {
        jdbc.update("UPDATE agent_tool_invocation SET status='OUTCOME_UNKNOWN',updated_at_ms=? WHERE run_id=? AND call_id=? AND status NOT IN ('COMPLETED','REJECTED')",
                System.currentTimeMillis(), runId, callId);
    }
    /** 只对同一已接受、尚未确认结果的原调用原子留存首次实际授权停止证据。 */
    public void unknownAfterAuthorizationStop(String runId, String callId, OriginalAuthorizationStop stop) {
        if (stop == null || !runId.equals(stop.runId())) { unknown(runId, callId); return; }
        int updated = jdbc.update("UPDATE agent_tool_invocation SET status='OUTCOME_UNKNOWN',authorization_stop_json=COALESCE(authorization_stop_json,?),updated_at_ms=? WHERE run_id=? AND call_id=? AND remote_association_json IS NOT NULL AND status IN ('EXECUTING','OUTCOME_UNKNOWN')",
                json(stop), System.currentTimeMillis(), runId, callId);
        if (updated == 0) unknown(runId, callId);
    }
    public void remoteAccepted(String runId, String callId, Object association) {
        String original = json(association);
        jdbc.update("UPDATE agent_tool_invocation SET remote_association_json=?,updated_at_ms=? WHERE run_id=? AND call_id=? AND status IN ('EXECUTING','OUTCOME_UNKNOWN') AND (remote_association_json IS NULL OR remote_association_json=?)",
                original, System.currentTimeMillis(), runId, callId, original);
        var actual = find(runId, callId);
        if (actual != null && actual.remoteAssociation() != null && !original.equals(actual.remoteAssociation()))
            throw new IllegalStateException("REMOTE_TASK_ASSOCIATION_CONFLICT");
    }
    public void snapshot(String runId, SkillExecutionSnapshot snapshot) {
        String id = hash(json(Map.of("hash", snapshot.contentHash(), "scope", snapshot.capabilityIds().stream().sorted().toList(), "source", snapshot.source())));
        try { jdbc.update("INSERT INTO agent_skill_snapshot(run_id,snapshot_id,owner,skill_name,skill_version,content_hash,snapshot_json) VALUES (?,?,?,?,?,?,?)",
                runId, id, snapshot.definition().owner(), snapshot.definition().name(), snapshot.definition().version(), snapshot.contentHash(), json(snapshot)); }
        catch (DuplicateKeyException exception) { /* Same immutable snapshot already persisted. */ }
    }
    public String hash(String text) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonical(text).getBytes(StandardCharsets.UTF_8))); }
        catch (Exception exception) { throw new IllegalArgumentException("TOOL_ARGUMENTS_INVALID", exception); }
    }
    public String canonical(String json) {
        try { return mapper.writeValueAsString(sort(mapper.readTree(json))); }
        catch (Exception exception) { throw new IllegalArgumentException("TOOL_ARGUMENTS_INVALID", exception); }
    }
    private JsonNode sort(JsonNode node) {
        if (node.isObject()) {
            ObjectNode sorted = mapper.createObjectNode();
            TreeMap<String, JsonNode> fields = new TreeMap<>(); node.fields().forEachRemaining(entry -> fields.put(entry.getKey(), entry.getValue()));
            fields.forEach((key, value) -> sorted.set(key, sort(value))); return sorted;
        }
        if (node.isArray()) { ArrayNode array = mapper.createArrayNode(); node.forEach(item -> array.add(sort(item))); return array; }
        return node;
    }
    public String json(Object value) {
        try { return mapper.writeValueAsString(value); } catch (Exception exception) { throw new IllegalStateException(exception); }
    }
    public <T> T read(String json, Class<T> type) {
        try { return mapper.readValue(json, type); } catch (Exception exception) { throw new IllegalStateException(exception); }
    }
    public record Invocation(String runId, String callId, String capabilityId, String argumentsHash,
                             String status, String result, String remoteAssociation, String executionMetadata,
                             String authorizationStop) {}
}
