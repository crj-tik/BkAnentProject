package com.bkanent.agent.workflow;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.function.Supplier;

@Component
final class SupervisedPublicationStore {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final TransactionTemplate transaction;

    SupervisedPublicationStore(JdbcTemplate jdbc, ObjectMapper json, PlatformTransactionManager manager) {
        this.jdbc = jdbc;
        this.json = json;
        this.transaction = new TransactionTemplate(manager);
    }

    <T> T atomic(Supplier<T> work) {
        return transaction.execute(ignored -> work.get());
    }

    void register(String run, String actor, long department, String session) {
        try {
            jdbc.update("INSERT INTO agent_supervised_publication_workflow(run_id,actor_id,department_id,session_id,state_json) VALUES (?,?,?,?,?)",
                    run, actor, department, session, encode(State.empty()));
        } catch (DuplicateKeyException existing) {
            // The scoped, locked read below must still match the owner and department.
        }
    }

    Row find(String run, String actor, long department, boolean lock) {
        return jdbc.query("SELECT session_id,state_json,active_request_id,lease_until_ms"
                        + " FROM agent_supervised_publication_workflow WHERE run_id=? AND actor_id=? AND department_id=?"
                        + (lock ? " FOR UPDATE" : ""),
                (rs, n) -> new Row(run, rs.getString(1), decode(rs.getString(2), State.class), rs.getString(3),
                        rs.getLong(4)), run, actor, department).stream().findFirst().orElse(null);
    }

    Command command(String run, String request) {
        return jdbc.query("SELECT input_hash,outbound_json,response_json FROM agent_supervised_publication_command WHERE run_id=? AND request_id=?",
                (rs, n) -> new Command(rs.getString(1), decode(rs.getString(2), JsonNode.class),
                        decode(rs.getString(3), JsonNode.class)), run, request).stream().findFirst().orElse(null);
    }

    void insert(String run, String request, String hash, JsonNode outbound) {
        jdbc.update("INSERT INTO agent_supervised_publication_command(run_id,request_id,input_hash,outbound_json) VALUES (?,?,?,?)",
                run, request, hash, encode(outbound));
    }

    void recordPrepareOrigin(String run, String request, long company, long department,
                             String actor, String operation, String outboundHash) {
        // 只为同一次新增命令写入原准入，已存在的旧命令和原回执永不补写。
        one(jdbc.update("UPDATE agent_supervised_publication_command SET prepare_company_id=?,prepare_department_id=?,"
                        + "prepare_actor_id=?,prepare_operation=?,prepare_outbound_hash=?"
                        + " WHERE run_id=? AND request_id=? AND prepare_company_id IS NULL AND response_json IS NULL",
                company, department, actor, operation, outboundHash, run, request));
    }

    void claim(String run, String request, String token, State state, long now, long deadline) {
        one(jdbc.update("UPDATE agent_supervised_publication_workflow SET state_json=?,active_request_id=?,lease_token=?,lease_until_ms=?"
                        + " WHERE run_id=? AND (lease_token IS NULL OR lease_until_ms<=?)",
                encode(state), request, token, deadline, run, now));
    }

    void finish(String run, String request, String token, State state, JsonNode response, long now) {
        atomic(() -> {
            one(jdbc.update("UPDATE agent_supervised_publication_workflow SET state_json=?,active_request_id=NULL,lease_token=NULL,lease_until_ms=0"
                            + " WHERE run_id=? AND active_request_id=? AND lease_token=? AND lease_until_ms>?",
                    encode(state), run, request, token, now));
            one(jdbc.update("UPDATE agent_supervised_publication_command SET response_json=? WHERE run_id=? AND request_id=? AND response_json IS NULL",
                    encode(response), run, request));
            return null;
        });
    }

    void release(String run, String token) {
        jdbc.update("UPDATE agent_supervised_publication_workflow SET lease_token=NULL,lease_until_ms=0 WHERE run_id=? AND lease_token=?",
                run, token);
    }

    private String encode(Object value) {
        try { return json.writeValueAsString(value); }
        catch (JsonProcessingException invalid) { throw new IllegalStateException("PUBLICATION_STATE_INVALID"); }
    }

    private <T> T decode(String value, Class<T> type) {
        if (value == null) return null;
        try { return json.readValue(value, type); }
        catch (JsonProcessingException invalid) { throw new IllegalStateException("PUBLICATION_STATE_INVALID"); }
    }

    private static void one(int updated) {
        if (updated != 1) throw new IllegalStateException("PUBLICATION_COMMAND_BUSY");
    }

    record Row(String run, String session, State state, String activeRequest, long leaseUntil) { }
    record Command(String hash, JsonNode outbound, JsonNode response) { }
    record State(String rootMessage, String fingerprint, JsonNode approvedDraft, JsonNode plan, JsonNode outcome,
                 String approvalId, Long expiresMs, Long planExpiresMs, String lastConfirmChallenge) {
        State {
            if (approvedDraft != null && approvedDraft.isNull()) approvedDraft = null;
            if (plan != null && plan.isNull()) plan = null;
            if (outcome != null && outcome.isNull()) outcome = null;
        }
        static State empty() { return new State(null, null, null, null, null, null, null, null, null); }
    }
}
