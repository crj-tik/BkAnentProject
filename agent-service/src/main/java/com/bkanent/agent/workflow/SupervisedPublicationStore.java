package com.bkanent.agent.workflow;

import com.bkanent.agent.orchestration.OrchestrationStore;
import com.bkanent.common.a2a.workflow.MarketingRecoveryInventoryProof.PrepareAnchor;
import com.bkanent.common.a2a.workflow.MarketingRecoveryInventoryProof.ClickAnchor;
import com.bkanent.common.a2a.workflow.MarketingRecoveryInventoryProof.ClickState;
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

    void recordFirstLoginCheckOrigin(String run,String request,long company,long department,String actor,String operation,
                                     String digest,JsonNode outbound,State state) {
        // 只证实原发布点击的确切待登录及同版计划；刷新过的等待或历史无原准入不倒推。
        var parents=jdbc.query("""
                SELECT o.request_id,c.response_json,o.plan_id,o.plan_version,o.snapshot_hash,
                       o.content_id,o.content_revision,o.content_hash FROM agent_supervised_publication_click_origin o
                JOIN agent_supervised_publication_command c ON c.run_id=o.run_id AND c.request_id=o.request_id
                WHERE o.run_id=? AND o.company_id=? AND o.department_id=? AND o.actor_id=? AND o.task_id=?
                ORDER BY o.request_id LIMIT 65
                """,(rs,n)->new LoginParent(rs.getString(1),rs.getString(2),rs.getString(3),rs.getLong(4),rs.getString(5),
                rs.getString(6),rs.getLong(7),rs.getString(8)),run,company,department,actor,state.rootMessage());
        if(parents.size()>64) return;
        var plan=state.plan().path("ref");
        var draft=state.plan().at("/approvedDraft/draft/ref");
        var exact=parents.stream().filter(p->p.response()!=null && state.outcome().equals(decode(p.response(),JsonNode.class))
                && p.plan().equals(plan.path("planId").textValue()) && p.planVersion()==plan.path("planVersion").longValue()
                && p.snapshot().equals(plan.path("snapshotHash").textValue()) && p.draft().equals(draft.path("contentId").textValue())
                && p.revision()==draft.path("revision").longValue() && p.draftHash().equals(draft.path("contentHash").textValue())).toList();
        if (exact.size()!=1) return;
        one(jdbc.update("""
                INSERT INTO agent_supervised_publication_login_origin(run_id,request_id,publish_request_id,company_id,
                   department_id,actor_id,operation,message_id,wait_message_id,outbound_hash)
                VALUES (?,?,?,?,?,?,?,?,?,?)
                """,run,request,exact.get(0).request(),company,department,actor,operation,outbound.path("messageId").textValue(),
                outbound.path("inReplyTo").textValue(),digest));
    }

    private record LoginParent(String request,String response,String plan,long planVersion,String snapshot,
                               String draft,long revision,String draftHash) { }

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

    java.util.List<ClickAnchor> originalPublicationClicks(String actor,long company,long department,long cutoff,int limit) {
        // 按原经办人的原命令全集取样；只有已认得的其它动作或已证异域能排除。
        var candidates=jdbc.query("""
                SELECT w.run_id,w.department_id,w.state_json,w.active_request_id,w.lease_until_ms,
                       c.outbound_json,c.response_json,o.company_id,o.department_id,o.actor_id,o.operation,
                       o.outbound_hash,o.task_id,o.message_id,o.wait_message_id,o.content_id,o.content_revision,
                       o.content_hash,o.plan_id,o.plan_version,o.snapshot_hash
                  FROM agent_supervised_publication_workflow w
                  LEFT JOIN agent_supervised_publication_command c ON c.run_id=w.run_id
                  LEFT JOIN agent_supervised_publication_click_origin o ON o.run_id=c.run_id AND o.request_id=c.request_id
                 WHERE w.actor_id=? ORDER BY w.run_id,c.request_id LIMIT ?
                """,(rs,n)->new ClickCandidate(rs.getString(1),rs.getLong(2),rs.getString(3),rs.getString(4),rs.getLong(5),
                rs.getString(6),rs.getString(7),rs.getObject(8,Long.class),rs.getObject(9,Long.class),rs.getString(10),
                rs.getString(11),rs.getString(12),rs.getString(13),rs.getString(14),rs.getString(15),rs.getString(16),
                rs.getLong(17),rs.getString(18),rs.getString(19),rs.getLong(20),rs.getString(21)),actor,limit+1);
        if (candidates.size()>limit) return null;
        var hashes=new OrchestrationStore(jdbc,json);
        var result=new java.util.ArrayList<ClickAnchor>();
        for(var c:candidates) {
            try {
                var wire=decode(c.outbound(),JsonNode.class);
                if (wire==null || !c.run().equals(wire.path("workflowId").textValue())) return null;
                String kind=wire.path("kind").textValue();
                String action=wire.path("action").textValue();
                if ("REQUEST".equals(kind) && java.util.Set.of("marketing.publish.prepare","marketing.publish.republish",
                        "marketing.publish.mark-not-published","marketing.publish.mark-published").contains(action)) continue;
                if (!"RESUME_HUMAN".equals(kind)) return null;
                String decision=wire.at("/payload/decision").textValue();
                if ("CHECK_LOGIN".equals(decision) || "REPUBLISH".equals(decision)) continue;
                if (!"PUBLISH".equals(decision) || !"marketing.publish.prepare".equals(action)) return null;
                if (c.company()==null || c.company()<1 || c.department()==null || c.department()!=c.workflowDept()
                        || !actor.equals(c.actor()) || !"marketing.campaign.publish".equals(c.operation())
                        || !hashes.hash(c.outbound()).equals(c.commandHash())
                        || !wire.path("messageId").asText().equals(c.message()) || !wire.path("inReplyTo").asText().equals(c.waitMessage())
                        || !wire.at("/payload/agentTaskId").asText().equals(c.task())) return null;
                if (c.company()!=company || c.department()!=department) continue;
                if (c.active()!=null || c.lease()>0) return null;
                var state=decode(c.state(),State.class);
                var response=decode(c.response(),JsonNode.class);
                if (response==null || state.plan()==null || !c.task().equals(state.rootMessage())
                        || !c.message().equals(response.path("inReplyTo").textValue())
                        || !c.run().equals(response.path("workflowId").textValue())) return null;
                var plan=state.plan().path("ref");
                var draft=state.plan().at("/approvedDraft/draft/ref");
                if (!c.plan().equals(plan.path("planId").textValue()) || c.planVersion()!=plan.path("planVersion").longValue()
                        || !c.snapshot().equals(plan.path("snapshotHash").textValue()) || !c.draft().equals(draft.path("contentId").textValue())
                        || c.revision()!=draft.path("revision").longValue() || !c.draftHash().equals(draft.path("contentHash").textValue())) return null;
                String status=response.path("status").textValue();
                ClickState current;
                String attempt=null,receipt=null;
                if ("WAITING_HUMAN".equals(status) && "marketing.restore-channel-login".equals(response.at("/payload/humanAction").textValue())) {
                    // 新确认或其它已完成动作会替代旧等待，旧响应不再当成现待办。
                    if (!response.equals(state.outcome())) continue;
                    if (state.expiresMs()==null || state.expiresMs()<=cutoff || !plan.equals(response.at("/payload/view/plan"))) return null;
                    current=ClickState.WAIT_LOGIN_NO_ATTEMPT;
                } else if ("SUCCEEDED".equals(status) && "OUTCOME_UNKNOWN".equals(response.at("/payload/status").textValue())
                        && plan.equals(response.at("/payload/plan"))) {
                    attempt=response.at("/payload/attemptId").textValue();
                    receipt=response.at("/payload/receiptId").textValue();
                    if (receipt==null) return null;
                    current=ClickState.OUTCOME_UNKNOWN;
                } else if ("FAILED".equals(status)
                        && "PUBLICATION_QUEUE_OUTCOME_UNKNOWN".equals(response.at("/payload/code").textValue())) {
                    attempt=response.at("/payload/diagnosticId").textValue();
                    current=ClickState.OUTCOME_UNKNOWN;
                } else return null; // ENQUEUED 尚无本协议独立的物理消息证明，不算空或外发。
                var original=new PrepareAnchor(c.task(),c.commandHash(),c.draft(),c.revision(),c.draftHash(),
                        c.plan(),c.planVersion(),c.snapshot(),response.path("messageId").textValue());
                result.add(new ClickAnchor(current,original,c.message(),c.waitMessage(),attempt,receipt));
            } catch (IllegalArgumentException | IllegalStateException | NullPointerException malformed) { return null; }
        }
        return java.util.List.copyOf(result);
    }

    private record ClickCandidate(String run,long workflowDept,String state,String active,long lease,String outbound,
            String response,Long company,Long department,String actor,String operation,String commandHash,String task,
            String message,String waitMessage,String draft,long revision,String draftHash,String plan,long planVersion,String snapshot) { }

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
