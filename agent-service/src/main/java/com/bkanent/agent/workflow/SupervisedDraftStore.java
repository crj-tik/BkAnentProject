package com.bkanent.agent.workflow;

import com.bkanent.common.a2a.workflow.MarketingSaveLineage;
import com.bkanent.common.a2a.workflow.MarketingReturnLineage;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.function.Supplier;

@Component
final class SupervisedDraftStore {
    private static final String TABLE = "agent_supervised_draft_workflow";
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final TransactionTemplate transaction;

    SupervisedDraftStore(JdbcTemplate jdbc, ObjectMapper json, PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.json = json;
        this.transaction = new TransactionTemplate(transactionManager);
    }

    <T> T atomic(Supplier<T> work) {
        return transaction.execute(ignored -> work.get());
    }

    private AgentHrScopeAdmission hrAdmission;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void bindHrScopeAdmission(AgentHrScopeAdmission scope){hrAdmission=scope;}

    void register(String run,String actor,String session,long now){
        if(hrAdmission==null){insertOriginal(run,actor,session,now);return;}
        hrAdmission.create(AgentHrScopeAdmission.Kind.SUPERVISED_DRAFT,run,actor,()->{insertOriginal(run,actor,session,now);return null;});
    }

    private void insertOriginal(String run, String actor, String session, long now) {
        try {
            jdbc.update("INSERT INTO agent_supervised_draft_workflow(run_id,actor_id,session_id,state_json,updated_ms) VALUES (?,?,?,?,?)",
                    run, actor, session, encode(State.empty()), now);
        } catch (DuplicateKeyException alreadyRegistered) {
            // The locked owner lookup, not a duplicate ID, determines access.
        }
    }

    Row find(String actor, String run, boolean lock) {
        String sql = "SELECT * FROM " + TABLE + " WHERE run_id=? AND actor_id=?";
        return first(jdbc.query(lock ? sql + " FOR UPDATE" : sql, this::row, run, actor));
    }

    Row withRecovery(String actor, String run, long now) {
        return first(jdbc.query("""
                SELECT w.*, CASE WHEN w.lease_token IS NULL OR w.lease_until_ms<=? THEN c.required_operation END AS recovery_operation
                FROM agent_supervised_draft_workflow w
                LEFT JOIN agent_supervised_draft_command c ON c.run_id=w.run_id AND c.request_id=w.active_request_id
                    AND c.result_json IS NULL
                WHERE w.run_id=? AND w.actor_id=?
                """, (rs, n) -> {
                    Row row = row(rs, n);
                    return new Row(row.run(), row.actor(), row.session(), row.state(), row.activeRequest(),
                            rs.getString("recovery_operation"));
                }, now, run, actor));
    }

    Row byApproval(String actor, String approval, long now) {
        return first(jdbc.query("SELECT * FROM " + TABLE + " WHERE approval_id=? AND actor_id=? AND approval_expires_ms>?",
                this::row, approval, actor, now));
    }

    List<Row> pending(String actor, long now, int limit, long offset) {
        return jdbc.query("SELECT * FROM " + TABLE + " WHERE actor_id=? AND approval_id IS NOT NULL AND approval_expires_ms>?"
                + " ORDER BY updated_ms DESC, run_id LIMIT ? OFFSET ?", this::row, actor, now, limit, offset);
    }

    List<RecentRun> recent(String actor, int limit, long offset) {
        return jdbc.query("""
                SELECT run_id, state_json, updated_ms
                FROM agent_supervised_draft_workflow
                WHERE actor_id=?
                ORDER BY updated_ms DESC, run_id ASC
                LIMIT ? OFFSET ?
                """, (rs, n) -> new RecentRun(rs.getString("run_id"),
                decode(rs.getString("state_json"), State.class), rs.getLong("updated_ms")), actor, limit, offset);
    }

    List<RecoveryItem> recoverable(String actor, long now, boolean write, boolean review, int limit, long offset) {
        return jdbc.query("""
                SELECT w.run_id, w.updated_ms
                FROM agent_supervised_draft_workflow w
                JOIN agent_supervised_draft_command c ON c.run_id=w.run_id AND c.request_id=w.active_request_id
                    AND c.result_json IS NULL
                WHERE w.actor_id=? AND (w.lease_token IS NULL OR w.lease_until_ms<=?)
                  AND ((? AND c.required_operation='marketing.draft.write.own')
                       OR (? AND c.required_operation='marketing.draft.review.own'))
                ORDER BY w.updated_ms DESC, w.run_id ASC
                LIMIT ? OFFSET ?
                """, (rs, row) -> new RecoveryItem(rs.getString("run_id"), rs.getLong("updated_ms")),
                actor, now, write, review, limit, offset);
    }

    String recoveryOperation(String actor, String run, String session, String request) {
        return first(jdbc.query("""
                SELECT c.required_operation
                FROM agent_supervised_draft_workflow w
                JOIN agent_supervised_draft_command c ON c.run_id=w.run_id AND c.request_id=?
                WHERE w.run_id=? AND w.actor_id=? AND w.session_id=?
                    AND (c.result_json IS NOT NULL OR c.request_id=w.active_request_id)
                """, (rs, n) -> rs.getString(1), request, run, actor, session));
    }

    Receipt receipt(String run, String request) {
        return first(jdbc.query("SELECT input_hash,required_operation,result_json FROM agent_supervised_draft_command WHERE run_id=? AND request_id=?",
                (rs, n) -> new Receipt(rs.getString(1), rs.getString(2), decode(rs.getString(3), JsonNode.class)), run, request));
    }

    void insertReceipt(String run, String request, String hash, String operation) {
        jdbc.update("INSERT INTO agent_supervised_draft_command(run_id,request_id,input_hash,required_operation) VALUES (?,?,?,?)",
                run, request, hash, operation);
    }

    void insertCommandOrigin(Row row, String request, long company, long department,
                             long permissionRevision, long credentialEpoch, long now) {
        // 与新命令同一事务只插一次；不得在重放、续租或恢复时回填原属范围。
        checkOne(jdbc.update("""
                INSERT INTO agent_supervised_draft_command_origin
                    (run_id,request_id,actor_id,company_id,department_id,permission_revision,credential_epoch,admitted_ms)
                VALUES (?,?,?,?,?,?,?,?)
                """, row.run(), request, row.actor(), company, department, permissionRevision, credentialEpoch, now));
    }

    // 只取当前原命令；历史无原属及其他部门不出现在这份证明里，也不统计它们的数量。
    List<PendingOrigin> originalRecoveryCandidates(String actor, long company, long department, long now, int limit) {
        return jdbc.query("""
                SELECT o.run_id,o.request_id
                FROM agent_supervised_draft_command_origin o
                JOIN agent_supervised_draft_workflow w ON w.run_id=o.run_id AND w.actor_id=o.actor_id
                    AND w.active_request_id=o.request_id
                JOIN agent_supervised_draft_command c ON c.run_id=o.run_id AND c.request_id=o.request_id
                WHERE o.actor_id=? AND o.company_id=? AND o.department_id=? AND c.result_json IS NULL
                  AND (w.lease_token IS NULL OR w.lease_until_ms<=?)
                ORDER BY o.run_id,o.request_id LIMIT ?
                """, (rs, row) -> new PendingOrigin(rs.getString(1), rs.getString(2)), actor, company, department,
                now, limit);
    }

    InFlightSlice inspectOriginalInFlight(String actor,long company,long department,long at,int limit) {
        // LEFT JOIN 保留缺原属和矛盾行；受信原组织严格后置，旧账不可在 SQL 中被筛掉。
        var matches=jdbc.query("""
                SELECT w.run_id,w.active_request_id,w.lease_token,w.lease_until_ms,w.state_json,
                       c.required_operation,c.result_json,c.input_hash,o.actor_id,o.company_id,o.department_id
                FROM agent_supervised_draft_workflow w
                LEFT JOIN agent_supervised_draft_command c ON c.run_id=w.run_id AND c.request_id=w.active_request_id
                LEFT JOIN agent_supervised_draft_command_origin o ON o.run_id=w.run_id AND o.request_id=w.active_request_id
                WHERE w.actor_id=? AND (w.active_request_id IS NOT NULL OR (w.lease_token IS NOT NULL AND w.lease_until_ms>?))
                ORDER BY w.run_id LIMIT ?
                """,(r,n)->new FlightRow(r.getString(1),r.getString(2),r.getString(3),r.getLong(4),r.getString(5),
                r.getString(6),r.getString(7),r.getString(8),r.getString(9),r.getLong(10),r.getLong(11)),actor,at,limit+1);
        if (matches.size()>limit) return InFlightSlice.unproven();
        var result=new java.util.ArrayList<InFlightOrigin>();
        for (var row:matches) {
            if (row.lease()!=null && row.leaseUntil()>at || row.request()==null || !actor.equals(row.actor())
                    || row.company()<=0 || row.department()<=0 || row.result()!=null || row.operation()==null
                    || row.inputHash()==null || !row.inputHash().matches("[a-f0-9]{64}")) return InFlightSlice.unproven();
            // 有组织正本可明确排除异部门；不会为它返回动作或数量。
            if (row.company()!=company || row.department()!=department) continue;
            final State state;
            try { state=decode(row.state(),State.class); }
            catch (RuntimeException bad) { return InFlightSlice.unproven(); }
            if (state==null || state.status()==null || !java.util.Set.of("RECOVERY_REQUIRED","RUNNING").contains(state.status())) return InFlightSlice.unproven();
            try {
                var save=readSaveLineage(actor,company,department,row.run(),row.request()).orElse(null);
                if (save!=null && save.accepted()==null) {
                    result.add(new InFlightOrigin(save,null,row.inputHash()));
                    continue;
                }
                var decision=readPendingReturn(actor,company,department,row.run(),row.request()).orElse(null);
                if (decision==null) return InFlightSlice.unproven();
                result.add(new InFlightOrigin(null,decision,row.inputHash()));
            } catch (IllegalStateException malformed) { return InFlightSlice.unproven(); }
        }
        return new InFlightSlice(true,List.copyOf(result));
    }

    record InFlightSlice(boolean complete,List<InFlightOrigin> items) {
        static InFlightSlice unproven() { return new InFlightSlice(false,List.of()); }
    }
    record InFlightOrigin(MarketingSaveLineage.AgentCommand save,MarketingReturnLineage.Pending decision,String admissionHash) { }
    private record FlightRow(String run,String request,String lease,long leaseUntil,String state,String operation,String result,
            String inputHash,String actor,long company,long department) { }

    record PendingOrigin(String run, String request) { }

    LiveReviewSlice liveReviewInventory(String actor,long company,long department,long at,long deadline,int limit) {
        // 先界定原经办全部运行态，不能先按原组织或只看可证行再将缺失历史误算为空。
        var all=jdbc.query("""
                SELECT run_id,active_request_id,approval_id,approval_expires_ms,lease_token,lease_until_ms,state_json
                FROM agent_supervised_draft_workflow WHERE actor_id=? ORDER BY run_id LIMIT ?
                """,(rs,n)->new ReviewRun(rs.getString(1),rs.getString(2),rs.getString(3),rs.getObject(4,Long.class),
                rs.getString(5),rs.getLong(6),rs.getString(7)),actor,limit+1);
        if (all.size()>limit) return LiveReviewSlice.unproven();
        var items=new java.util.ArrayList<ReviewOpenItem>();
        int remaining=limit;
        for (var workflow:all) {
            if (workflow.lease()!=null && workflow.leaseUntil()>at) return LiveReviewSlice.unproven();
            final State state;
            try { state=decode(workflow.state(),State.class); }
            catch (RuntimeException malformed) { return LiveReviewSlice.unproven(); }
            if (state==null || state.status()==null) return LiveReviewSlice.unproven();
            boolean waiting="WAITING_HUMAN".equals(state.status());
            if (!waiting && workflow.approval()==null) continue;
            if (!waiting || workflow.approval()==null || workflow.expires()==null
                    || !workflow.approval().equals(state.approval())) return LiveReviewSlice.unproven();
            // 到期任务不是仍待审，但未确认的在途决定仍属于其它未证恢复域。
            if (workflow.expires()<=at) continue;
            if (workflow.active()!=null || workflow.expires()<deadline) return LiveReviewSlice.unproven();
            var submitted=jdbc.query("""
                    SELECT c.request_id,c.result_json,o.actor_id,o.company_id,o.department_id
                    FROM agent_supervised_draft_command c
                    LEFT JOIN agent_supervised_draft_command_origin o ON o.run_id=c.run_id AND o.request_id=c.request_id
                    WHERE c.run_id=? AND c.required_operation IN ('marketing.draft.submit','marketing.draft.submit-with-images',
                        'marketing.draft.submit-with-licensed-images') ORDER BY c.request_id LIMIT ?
                    """,(rs,n)->new ReviewSubmit(rs.getString(1),rs.getString(2),rs.getString(3),rs.getLong(4),rs.getLong(5)),
                    workflow.run(),remaining+1);
            if (submitted.size()>remaining) return LiveReviewSlice.unproven();
            remaining-=submitted.size();
            ReviewSubmit matched=null;
            for (var candidate:submitted) {
                if (candidate.result()==null) continue;
                final JsonNode result;
                try { result=decode(candidate.result(),JsonNode.class); }
                catch (RuntimeException malformed) { return LiveReviewSlice.unproven(); }
                if (result==null || !workflow.approval().equals(result.path("approvalId").asText())) continue;
                if (matched!=null || !actor.equals(candidate.actor()) || candidate.company()<=0 || candidate.department()<=0
                        || !"WAITING_HUMAN".equals(result.path("status").asText())) return LiveReviewSlice.unproven();
                matched=candidate;
            }
            if (matched==null) return LiveReviewSlice.unproven();
            // 已确定归属另一原部门时仍核对稿版和结果，仅不输出该项。
            var exact=readHandoffApproval(actor,matched.company(),matched.department(),workflow.run(),matched.request(),
                    workflow.approval(),at);
            if (exact.isEmpty()) return LiveReviewSlice.unproven();
            if (matched.company()==company && matched.department()==department) items.add(new ReviewOpenItem(matched.request(),exact.get()));
        }
        return new LiveReviewSlice(true,List.copyOf(items));
    }

    record LiveReviewSlice(boolean complete,List<ReviewOpenItem> items) {
        static LiveReviewSlice unproven() { return new LiveReviewSlice(false,List.of()); }
    }
    record ReviewOpenItem(String request,HandoffApproval approval) { }
    private record ReviewRun(String run,String active,String approval,Long expires,String lease,long leaseUntil,String state) { }
    private record ReviewSubmit(String request,String result,String actor,long company,long department) { }

    // 必须在同一只读串行快照中先枚举原经办全部现行任务，再核对证据；不能先按签名组织过滤。
    boolean hasUnverifiedHandoffWorkflow(String actor, long company, long department, long now, int limit) {
        var candidates = jdbc.query("""
                SELECT run_id,active_request_id,approval_id,lease_token,lease_until_ms
                FROM agent_supervised_draft_workflow WHERE actor_id=? AND (
                    active_request_id IS NOT NULL OR (approval_id IS NOT NULL AND
                    (approval_expires_ms IS NULL OR approval_expires_ms>?)))
                ORDER BY run_id LIMIT ?
                """, (rs, row) -> new HandoffCandidate(rs.getString(1), rs.getString(2),
                rs.getString(3), rs.getString(4), rs.getLong(5)), actor, now, limit + 1);
        if (candidates.size() > limit) return true;
        int remaining = limit;
        for (var candidate : candidates) {
            if (candidate.lease() != null && candidate.leaseUntil() > now) return true;
            if (candidate.request() != null) {
                var save = readSaveLineage(actor, company, department, candidate.run(), candidate.request())
                        .filter(command -> command.accepted() == null);
                if (save.isEmpty() && readPendingReturn(actor, company, department, candidate.run(), candidate.request()).isEmpty()) {
                    return true;
                }
            }
            if (candidate.approval() != null) {
                var requests = jdbc.queryForList("""
                        SELECT c.request_id FROM agent_supervised_draft_command c
                        JOIN agent_supervised_draft_command_origin o ON o.run_id=c.run_id AND o.request_id=c.request_id
                        WHERE c.run_id=? AND o.actor_id=? AND o.company_id=? AND o.department_id=?
                          AND c.required_operation IN ('marketing.draft.submit','marketing.draft.submit-with-images',
                              'marketing.draft.submit-with-licensed-images')
                        ORDER BY c.request_id LIMIT ?
                        """, String.class, candidate.run(), actor, company, department, remaining + 1);
                if (requests.size() > remaining || requests.stream().filter(request ->
                        readHandoffApproval(actor, company, department, candidate.run(), request, candidate.approval(), now)
                                .isPresent()).count() != 1) return true;
                remaining -= requests.size();
            }
        }
        return false;
    }

    private record HandoffCandidate(String run, String request, String approval, String lease, long leaseUntil) { }

    // 只供上游已验签的交接证据读取。在同一次 SQL 上锁定原准入范围、原待办与实际稿版。
    java.util.Optional<HandoffApproval> readHandoffApproval(String actor, long company, long department,
            String run, String originalRequest, String approval, long now) {
        var rows = jdbc.query("""
                SELECT w.state_json,c.result_json
                FROM agent_supervised_draft_workflow w
                JOIN agent_supervised_draft_command c ON c.run_id=w.run_id
                JOIN agent_supervised_draft_command_origin o ON o.run_id=c.run_id AND o.request_id=c.request_id
                    AND o.actor_id=w.actor_id
                WHERE w.actor_id=? AND o.company_id=? AND o.department_id=? AND w.run_id=?
                  AND c.request_id=? AND w.approval_id=? AND w.approval_expires_ms>?
                  AND w.active_request_id IS NULL AND (w.lease_token IS NULL OR w.lease_until_ms<=?)
                  AND c.result_json IS NOT NULL AND c.required_operation IN
                    ('marketing.draft.submit','marketing.draft.submit-with-images','marketing.draft.submit-with-licensed-images')
                """, (rs, row) -> {
                    var state = decode(rs.getString(1), State.class);
                    var result = decode(rs.getString(2), JsonNode.class);
                    if (state == null || state.draft() == null || result == null
                            || !"WAITING_HUMAN".equals(state.status()) || !approval.equals(state.approval())
                            || !"WAITING_HUMAN".equals(result.path("status").asText())
                            || !approval.equals(result.path("approvalId").asText())
                            || !run.equals(result.path("runId").asText())) return null;
                    var ref = state.draft().path("ref");
                    var id = ref.path("contentId").asText();
                    var revision = ref.path("revision");
                    var hash = ref.path("contentHash").asText();
                    if (!ref.equals(result.at("/draft/ref")) || !id.matches("mwd-[A-Za-z0-9_-]{1,36}")
                            || !revision.isIntegralNumber() || !revision.canConvertToLong() || revision.longValue() < 1
                            || !hash.matches("[a-f0-9]{64}")) return null;
                    return new HandoffApproval(run, approval, id, revision.longValue(), hash);
                }, actor, company, department, run, originalRequest, approval, now, now);
        return rows.size() == 1 ? java.util.Optional.ofNullable(rows.get(0)) : java.util.Optional.empty();
    }

    // 无结果表示不能核实单项，不能作为空清单或办结；不返回原会话、正文或授权。
    record HandoffApproval(String runId, String approvalId, String contentId, long revision, String contentHash) { }


    // 只供内部精确对账。客户端当前组织不是原归属，也不查询或返回其他命令及私人会话。
    java.util.Optional<MarketingSaveLineage.AgentCommand> readSaveLineage(
            String actor, long originalCompany, long originalDepartment, String run, String request) {
        var command = first(jdbc.query("""
                SELECT w.active_request_id,w.state_json,c.result_json
                FROM agent_supervised_draft_command_origin o
                JOIN agent_supervised_draft_workflow w ON w.run_id=o.run_id AND w.actor_id=o.actor_id
                JOIN agent_supervised_draft_command c ON c.run_id=o.run_id AND c.request_id=o.request_id
                WHERE o.run_id=? AND o.request_id=? AND o.actor_id=? AND o.company_id=? AND o.department_id=?
                  AND c.required_operation='marketing.draft.write.own'
                """, (rs, n) -> new SaveSource(rs.getString(1), rs.getString(2), rs.getString(3)),
                run, request, actor, originalCompany, originalDepartment));
        if (command == null) return java.util.Optional.empty();
        try {
            if (command.result() == null) {
                if (!request.equals(command.active())) return java.util.Optional.empty();
                var state = decode(command.state(), State.class);
                var root = state == null ? null : state.root();
                if (!saveRoot(root, run, request)) return java.util.Optional.empty();
                var origin = new MarketingSaveLineage.Origin(actor, originalCompany, originalDepartment, run, request,
                        root.path("messageId").textValue());
                var next = state.call() == null ? null : state.call().request();
                String continuation = saveContinuation(next, origin) ? next.path("messageId").textValue() : null;
                return java.util.Optional.of(new MarketingSaveLineage.AgentCommand(origin, continuation, null));
            }
            var local = decode(command.result(), JsonNode.class);
            if (!"SAVED".equals(local.path("status").textValue())) return java.util.Optional.empty();
            var exchanges = jdbc.query("""
                    SELECT request_json,result_json FROM agent_supervised_draft_exchange
                    WHERE run_id=? AND request_id=? LIMIT 17
                    """, (rs, n) -> new SavedExchange(decode(rs.getString(1), JsonNode.class), decode(rs.getString(2), JsonNode.class)),
                    run, request);
            if (exchanges.size() > 16) return java.util.Optional.empty();
            var roots = exchanges.stream().map(SavedExchange::sent).filter(root -> saveRoot(root, run, request)).toList();
            if (roots.size() != 1) return java.util.Optional.empty();
            var origin = new MarketingSaveLineage.Origin(actor, originalCompany, originalDepartment, run, request,
                    roots.get(0).path("messageId").textValue());
            var results = exchanges.stream().filter(exchange -> saveContinuation(exchange.sent(), origin)
                    && exchange.received() != null && "SUCCEEDED".equals(exchange.received().path("status").textValue())).toList();
            if (results.size() != 1) return java.util.Optional.empty();
            var result = results.get(0);
            var continuation = result.sent().path("messageId").textValue();
            var reply = result.received();
            var draft = reply.at("/payload/ref");
            if (!continuation.equals(reply.path("inReplyTo").textValue())
                    || !run.equals(reply.path("workflowId").textValue()) || !saveAction(reply)
                    || !SupervisedDraftCoordinator.MARKETING.equals(reply.path("sourceAgent").textValue())
                    || !draft.equals(local.at("/draft/ref"))) return java.util.Optional.empty();
            var saved = new MarketingSaveLineage.Saved(continuation, reply.path("messageId").textValue(),
                    draft.path("contentId").textValue(), draft.path("revision").longValue(), draft.path("contentHash").textValue());
            return java.util.Optional.of(new MarketingSaveLineage.AgentCommand(origin, continuation, saved));
        } catch (IllegalArgumentException malformed) {
            return java.util.Optional.empty();
        }
    }

    java.util.Optional<MarketingReturnLineage.Pending> readPendingReturn(
            String actor, long company, long department, String run, String request) {
        var stateJson = first(jdbc.query("""
                SELECT w.state_json
                FROM agent_supervised_draft_command_origin o
                JOIN agent_supervised_draft_workflow w ON w.run_id=o.run_id AND w.actor_id=o.actor_id
                    AND w.active_request_id=o.request_id
                JOIN agent_supervised_draft_command c ON c.run_id=o.run_id AND c.request_id=o.request_id
                WHERE o.run_id=? AND o.request_id=? AND o.actor_id=? AND o.company_id=? AND o.department_id=?
                  AND c.required_operation='marketing.draft.review.own' AND c.result_json IS NULL
                """, (rs, n) -> rs.getString(1), run, request, actor, company, department));
        if (stateJson == null) return java.util.Optional.empty();
        try {
            var state = decode(stateJson, State.class);
            if (state == null || state.root() == null || state.call() == null || state.call().request() == null
                    || state.draft() == null || !MarketingReturnLineage.ACTION.equals(state.root().path("action").textValue())) {
                return java.util.Optional.empty();
            }
            // 原 DECIDE 有自己的请求键；共享的提交根只用于定位 Marketing 任务。
            var origin = new MarketingSaveLineage.Origin(actor, company, department, run, request,
                    state.root().path("messageId").textValue());
            var outbound = state.call().request();
            if ("RESUME_DOMAIN".equals(outbound.path("kind").textValue())) {
                // 通过决定还要等房源复核；从原请求自己的已确认交换定位原决定，不能拿最近一次审核代替。
                var hops = jdbc.query("""
                        SELECT request_json,result_json FROM agent_supervised_draft_exchange
                        WHERE run_id=? AND request_id=? LIMIT 3
                        """, (rs, n) -> List.of(decode(rs.getString(1), JsonNode.class), decode(rs.getString(2), JsonNode.class)),
                        run, request);
                var parents = hops.stream().filter(pair -> "RESUME_HUMAN".equals(pair.get(0).path("kind").textValue())
                        && outbound.path("inReplyTo").equals(pair.get(1).path("messageId"))).toList();
                if (hops.size() != 2 || parents.size() != 1) return java.util.Optional.empty();
                var parent = parents.get(0);
                var listing = hops.stream().filter(pair -> "listing-agent".equals(pair.get(0).path("targetAgent").textValue())
                        && outbound.path("inReplyTo").equals(pair.get(0).path("causationId"))
                        && outbound.at("/payload/dependencyId").equals(pair.get(0).path("idempotencyKey"))
                        && pair.get(0).path("messageId").equals(pair.get(1).path("inReplyTo"))
                        && "SUCCEEDED".equals(pair.get(1).path("status").textValue())
                        && outbound.at("/payload/outcome/messageId").equals(pair.get(1).path("messageId"))
                        && outbound.at("/payload/outcome/payload").equals(pair.get(1).path("payload"))).count();
                if (listing != 1) return java.util.Optional.empty();
                var choice = state.call().humanDecision();
                MarketingReturnLineage.PriceChoice price = null;
                if ("KEEP_DRAFT_PRICE".equals(parent.get(0).at("/payload/decision").textValue())) {
                    // 只认本次选择绑定的调价通知和原审核号；旧命令无通知摘要时保留未知。
                    if (choice == null || !parent.get(0).at("/payload/decisionId").equals(choice.path("decisionId"))) {
                        return java.util.Optional.empty();
                    }
                    price = new MarketingReturnLineage.PriceChoice(choice.path("originalApprovalId").textValue(),
                            choice.path("priceNoticeHash").textValue());
                }
                return java.util.Optional.of(MarketingReturnLineage.approval(origin, parent.get(0), state.draft().path("ref"),
                        parent.get(1), outbound, price));
            }
            return java.util.Optional.of(MarketingReturnLineage.pending(origin, outbound, state.draft().path("ref")));
        } catch (IllegalArgumentException malformed) {
            return java.util.Optional.empty();
        }
    }

    private static boolean saveRoot(JsonNode root, String run, String request) {
        return saveAction(root) && "REQUEST".equals(root.path("kind").textValue())
                && run.equals(root.path("workflowId").textValue()) && request.equals(root.path("idempotencyKey").textValue())
                && SupervisedDraftCoordinator.MARKETING.equals(root.path("targetAgent").textValue());
    }

    private static boolean saveContinuation(JsonNode envelope, MarketingSaveLineage.Origin origin) {
        return saveAction(envelope) && "RESUME_DOMAIN".equals(envelope.path("kind").textValue())
                && origin.run().equals(envelope.path("workflowId").textValue())
                && origin.rootMessage().equals(envelope.at("/payload/agentTaskId").textValue())
                && SupervisedDraftCoordinator.MARKETING.equals(envelope.path("targetAgent").textValue());
    }

    private static boolean saveAction(JsonNode node) {
        return node != null && SupervisedDraftCoordinator.SAVE.equals(node.path("action").textValue());
    }

    private record SaveSource(String active, String state, String result) { }
    private record SavedExchange(JsonNode sent, JsonNode received) { }

    void claim(Row row, String request, State state, String token, long until, long now) {
        checkOne(jdbc.update("UPDATE " + TABLE + " SET state_json=?,active_request_id=?,approval_id=NULL,approval_expires_ms=NULL,"
                        + " lease_token=?,lease_until_ms=?,updated_ms=? WHERE run_id=? AND actor_id=? AND (lease_token IS NULL OR lease_until_ms<=?)",
                encode(state), request, token, until, now, row.run(), row.actor(), now));
    }

    void step(String run, String request, String token, State state, Exchange exchange, long until, long now) {
        atomic(() -> {
            checkOne(jdbc.update("UPDATE " + TABLE + " SET state_json=?,lease_until_ms=?,updated_ms=?"
                    + " WHERE run_id=? AND lease_token=? AND lease_until_ms>? AND active_request_id=?",
                    encode(state), until, now, run, token, now, request));
            if (exchange != null) recordExchange(run, request, exchange, now);
            return null;
        });
    }

    private void recordExchange(String run, String request, Exchange exchange, long now) {
        jdbc.update("INSERT INTO agent_supervised_draft_exchange(run_id,request_id,message_id,sdk_task_id,request_json,result_json,observed_ms) VALUES (?,?,?,?,?,?,?)",
                run, request, exchange.request().path("messageId").textValue(), exchange.sdkTaskId(),
                encode(exchange.request()), encode(exchange.result()), now);
    }

    void finish(String run, String request, String token, State state, JsonNode view, Exchange exchange, long now) {
        atomic(() -> {
            checkOne(jdbc.update("UPDATE " + TABLE + " SET state_json=?,active_request_id=NULL,approval_id=?,approval_expires_ms=?,"
                            + " lease_token=NULL,lease_until_ms=0,updated_ms=? WHERE run_id=? AND lease_token=? AND lease_until_ms>? AND active_request_id=?",
                    encode(state), state.approval(), state.expiresMs(), now, run, token, now, request));
            checkOne(jdbc.update("UPDATE agent_supervised_draft_command SET result_json=? WHERE run_id=? AND request_id=? AND result_json IS NULL",
                    encode(view), run, request));
            if (exchange != null) recordExchange(run, request, exchange, now);
            return null;
        });
    }

    void release(String run, String token) {
        jdbc.update("UPDATE " + TABLE + " SET lease_token=NULL,lease_until_ms=0 WHERE run_id=? AND lease_token=?", run, token);
    }

    private Row row(ResultSet rs, int n) throws SQLException {
        return new Row(rs.getString("run_id"), rs.getString("actor_id"), rs.getString("session_id"),
                decode(rs.getString("state_json"), State.class), rs.getString("active_request_id"));
    }

    private String encode(Object value) {
        try { return json.writeValueAsString(value); }
        catch (JsonProcessingException failure) { throw new IllegalStateException("DRAFT_STATE_INVALID", failure); }
    }

    private <T> T decode(String value, Class<T> type) {
        if (value == null) return null;
        try { return json.readValue(value, type); }
        catch (JsonProcessingException failure) { throw new IllegalStateException("DRAFT_STATE_INVALID", failure); }
    }

    private static void checkOne(int count) {
        if (count != 1) throw new IllegalStateException("DRAFT_COMMAND_BUSY");
    }

    private static <T> T first(List<T> values) {
        return values.isEmpty() ? null : values.get(0);
    }

    record Row(String run, String actor, String session, State state, String activeRequest, String recoveryOperation) {
        Row(String run, String actor, String session, State state, String activeRequest) {
            this(run, actor, session, state, activeRequest, null);
        }
    }
    record RecoveryItem(String run, long updatedMs) { }
    record RecentRun(String run, State state, long updatedMs) { }
    record Receipt(String hash, String operation, JsonNode result) { }
    record Call(JsonNode request, JsonNode pendingDomain, JsonNode humanDecision, State refreshBase) {
        Call(JsonNode request, JsonNode pendingDomain, JsonNode humanDecision) {
            this(request, pendingDomain, humanDecision, null);
        }
        Call {
            if (pendingDomain != null && pendingDomain.isNull()) pendingDomain = null;
            if (humanDecision != null && humanDecision.isNull()) humanDecision = null;
        }
    }
    record Exchange(String sdkTaskId, JsonNode request, JsonNode result) { }
    record State(String status, JsonNode draft, JsonNode failure, Call call, JsonNode root, String fingerprint,
                 JsonNode waitResult, String approval, Long expiresMs, String originalApproval) {
        State {
            if (draft != null && draft.isNull()) draft = null;
            if (failure != null && failure.isNull()) failure = null;
            if (root != null && root.isNull()) root = null;
            if (waitResult != null && waitResult.isNull()) waitResult = null;
        }
        static State empty() { return new State("EMPTY", null, null, null, null, null, null, null, null, null); }
    }
}
