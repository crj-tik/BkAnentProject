package com.bkanent.agent.workflow;

import com.bkanent.agent.orchestration.OrchestrationStore;
import com.bkanent.common.a2a.workflow.MarketingRecoveryInventoryProof.PrepareAnchor;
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

    void recordPublishOrigin(String run,String request,long company,long department,String actor,String operation,
                             String outboundHash,JsonNode outbound,State state) {
        // 新原指令、现等待快照和占用同一事务持久；原回执/最终投递结果仍写原命令账。
        var plan=state.plan().path("ref");
        var draft=state.plan().at("/approvedDraft/draft/ref");
        one(jdbc.update("""
                INSERT INTO agent_supervised_publication_click_origin(run_id,request_id,company_id,department_id,actor_id,
                    operation,outbound_hash,task_id,message_id,wait_message_id,content_id,content_revision,content_hash,
                    plan_id,plan_version,snapshot_hash)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """,run,request,company,department,actor,operation,outboundHash,state.rootMessage(),
                outbound.path("messageId").textValue(),outbound.path("inReplyTo").textValue(),draft.path("contentId").textValue(),
                draft.path("revision").longValue(),draft.path("contentHash").textValue(),plan.path("planId").textValue(),
                plan.path("planVersion").longValue(),plan.path("snapshotHash").textValue()));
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

    java.util.List<PrepareAnchor> originalPendingPrepare(String actor,long company,long department,long cutoff,int limit) {
        // 先读原经办人的全候选，再分原组织；缺证不能被正向过滤成空。null 表示未证。
        var runs=jdbc.query("""
                SELECT run_id,department_id,state_json,active_request_id,lease_until_ms
                  FROM agent_supervised_publication_workflow WHERE actor_id=? ORDER BY run_id LIMIT ?
                """,(rs,n)->new PrepareRun(rs.getString(1),rs.getLong(2),rs.getString(3),rs.getString(4),rs.getLong(5)),
                actor,limit+1);
        if (runs.size()>limit) return null;
        var hashes=new OrchestrationStore(jdbc,json);
        var result=new java.util.ArrayList<PrepareAnchor>();
        for(var run:runs) {
            if (run.active()!=null || run.lease()>0) return null;
            try {
                var state=decode(run.state(),State.class);
                var outcome=state.outcome();
                if (outcome==null || !outcome.isObject()) return null;
                String status=outcome.path("status").textValue();
                if ("SUCCEEDED".equals(status) || "FAILED".equals(status)) continue;
                if (!"WAITING_HUMAN".equals(status)) return null;
                String action=outcome.path("action").textValue();
                String human=outcome.at("/payload/humanAction").textValue();
                if ("marketing.publish.republish".equals(action) || "marketing.restore-channel-login".equals(human)
                        || "marketing.confirm-republish".equals(human)) continue;
                if (!"marketing.publish.prepare".equals(action) || !"marketing.confirm-publish".equals(human)
                        || state.expiresMs()==null || state.planExpiresMs()==null) return null;
                if (Math.min(state.expiresMs(),state.planExpiresMs())<=cutoff) return null;
                var commands=jdbc.query("""
                        SELECT input_hash,outbound_json,response_json,prepare_company_id,prepare_department_id,
                               prepare_actor_id,prepare_operation,prepare_outbound_hash
                          FROM agent_supervised_publication_command WHERE run_id=? ORDER BY request_id LIMIT ?
                        """,(rs,n)->new PrepareCommand(rs.getString(1),rs.getString(2),rs.getString(3),
                        rs.getObject(4,Long.class),rs.getObject(5,Long.class),rs.getString(6),rs.getString(7),rs.getString(8)),
                        run.run(),limit+1);
                if(commands.size()>limit) return null;
                var original=commands.stream().filter(command->state.rootMessage().equals(
                        decode(command.outbound(),JsonNode.class).path("messageId").textValue())).toList();
                if (original.size()!=1) return null;
                var c=original.get(0);
                if (c.company()==null || c.company()<1 || c.department()==null || c.department()!=run.department()
                        || !actor.equals(c.actor()) || !"marketing.campaign.prepare".equals(c.operation())
                        || c.hash()==null || !c.hash().matches("[a-f0-9]{64}")
                        || !hashes.hash(c.outbound()).equals(c.outboundHash())) return null;
                if (c.company()!=company || c.department()!=department) continue;
                var originalResponse=decode(c.response(),JsonNode.class);
                var outbound=decode(c.outbound(),JsonNode.class);
                if (!"REQUEST".equals(outbound.path("kind").textValue()) || !action.equals(outbound.path("action").textValue())
                        || !run.run().equals(outbound.path("workflowId").textValue())
                        || originalResponse==null || !originalResponse.equals(outcome)
                        || !state.rootMessage().equals(outcome.path("inReplyTo").textValue())
                        || !run.run().equals(outcome.path("workflowId").textValue())
                        || state.plan()==null || !state.plan().equals(outcome.at("/payload/view"))) return null;
                var draft=outbound.at("/payload/approvedDraft");
                if (!draft.equals(state.plan().at("/approvedDraft/draft/ref"))) return null;
                var plan=state.plan().path("ref");
                result.add(new PrepareAnchor(state.rootMessage(),c.outboundHash(),draft.path("contentId").textValue(),
                        draft.path("revision").longValue(),draft.path("contentHash").textValue(),plan.path("planId").textValue(),
                        plan.path("planVersion").longValue(),plan.path("snapshotHash").textValue(),outcome.path("messageId").textValue()));
            } catch (IllegalArgumentException | IllegalStateException | NullPointerException invalid) { return null; }
        }
        return java.util.List.copyOf(result);
    }

    private record PrepareRun(String run,long department,String state,String active,long lease) { }
    private record PrepareCommand(String hash,String outbound,String response,Long company,Long department,String actor,
                                  String operation,String outboundHash) { }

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
