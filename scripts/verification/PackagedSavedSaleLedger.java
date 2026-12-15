import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;

class PackagedSavedSaleLedger {
    static final ObjectMapper JSON = new ObjectMapper();

    public static void main(String... args) throws Exception {
        var target = JSON.readTree(Path.of(args[0]).toFile());
        String draft = target.path("contentId").asText();
        String hash = target.path("contentHash").asText();
        String listing = target.path("listingId").asText();
        String run = target.path("runId").asText();
        String session = target.path("sessionId").asText();
        var alternate = target.path("alternate");
        var pendingPath = Path.of(args[0]).resolveSibling("compat-pending-original.json");
        var pending = java.nio.file.Files.isRegularFile(pendingPath) ? JSON.readTree(pendingPath.toFile()) : null;
        int runs = (alternate.isObject() ? 2 : 1) + (pending == null ? 0 : 1);
        var publication = args.length == 5 ? JSON.readTree(Path.of(args[4]).toFile()) : null;
        long currentRevision = publication == null ? 1 : 2;
        try (var marketing = open(args[1], "bk_sale_reader", "BK_SALE_MYSQL_READ_PW");
                var agent = open(args[2], "bk_sale_agent_reader", "BK_SALE_AGENT_MYSQL_READ_PW");
                var memory = open(args[3], "bk_sale_memory_reader", "BK_SALE_MEMORY_MYSQL_READ_PW")) {
            // 审查真实 SAVE 写出的业务唯一值，不能用 HTTP 200 或预置稿件代替。
            expect(marketing, runs, "SELECT COUNT(*) FROM marketing_workflow_draft");
            expect(marketing, runs + (publication == null ? 0 : 1), "SELECT COUNT(*) FROM marketing_workflow_draft_revision");
            expect(marketing, publication == null ? 0 : 1, "SELECT COUNT(*) FROM marketing_workflow_draft_approval");
            var sql = """
                    SELECT r.draft_json,r.listing_snapshot_json FROM marketing_workflow_draft_revision r
                    JOIN marketing_workflow_draft d ON d.content_id=r.content_id
                    WHERE d.content_id=? AND d.owner_user_id=103 AND d.current_revision=?
                      AND r.revision_no=1 AND r.content_hash=? AND d.active_review_task_id IS NULL
                    """;
            try (var p = marketing.prepareStatement(sql)) {
                p.setString(1, draft); p.setLong(2, currentRevision); p.setString(3, hash);
                try (var rows = p.executeQuery()) {
                    if (!rows.next()) throw new AssertionError("营销库找不到签名命令产生的原稿");
                    var saved = JSON.readTree(rows.getString(1));
                    var snapshot = JSON.readTree(rows.getString(2));
                    if (!listing.equals(saved.at("/listingSnapshot/listingRef/sourceId").asText())
                            || !listing.equals(snapshot.path("listingId").asText())
                            || !"ON_SALE".equals(snapshot.path("listingStatus").asText())
                            || new BigDecimal(snapshot.path("askingPriceYuan").asText()).compareTo(new BigDecimal("9600000.01")) != 0)
                        throw new AssertionError("持久草稿没有绑定同房源的本次真实调价事实");
                }
            }
            expect(agent, runs, "SELECT COUNT(*) FROM agent_supervised_draft_workflow");
            expect(agent, 1, """
                    SELECT COUNT(*) FROM agent_supervised_draft_workflow
                    WHERE run_id=? AND actor_id='103' AND session_id=?
                    """, run, session);
            if (publication == null) {
                expect(agent, runs + (pending == null ? 0 : 1), "SELECT COUNT(*) FROM agent_supervised_draft_command");
            } else {
                var approved = publication.at("/plan/approvedDraft");
                var ref = approved.at("/draft/ref");
                var plan = publication.at("/plan/ref");
                var receipt = publication.path("receipt");
                if (!draft.equals(ref.path("contentId").asText()) || ref.path("revision").asLong() != currentRevision) {
                    throw new AssertionError("在售批准不是实际 SAVE 粗稿的确切下一版");
                }
                // 入队记录、独立审核、确切修订和成交来源必须指向同一套房的同一份在售稿。
                expect(marketing, 1, """
                        SELECT COUNT(*) FROM marketing_publication_delivery_attempt q
                        JOIN marketing_publication_workflow w ON w.task_id=q.task_id AND w.actor_user_id=q.actor_user_id
                        JOIN marketing_publication_workflow_receipt wr ON wr.task_id=w.task_id AND wr.message_id=q.message_id
                        JOIN marketing_workflow_draft_approval a ON a.content_id=q.content_id AND a.revision_no=q.content_revision
                        JOIN marketing_workflow_draft_revision r ON r.content_id=q.content_id AND r.revision_no=q.content_revision
                        JOIN marketing_trade_draft_sale_origin o ON o.legacy_content_id=r.content_id AND o.legacy_revision=r.revision_no
                          AND o.legacy_hash=r.content_hash AND o.actor_user_id=q.actor_user_id
                        JOIN marketing_trade_draft t ON t.draft_id=o.draft_id AND t.actor_user_id=o.actor_user_id
                        JOIN marketing_case_final_approval f ON f.draft_id=t.draft_id
                        JOIN marketing_publication_delivery_attempt case_q ON case_q.plan_id=f.decision_id
                          AND case_q.content_id=t.draft_id AND case_q.content_revision=f.revision
                        WHERE q.attempt_id=? AND q.receipt_id=? AND q.plan_id=? AND q.snapshot_hash=?
                          AND q.content_id=? AND q.content_revision=? AND q.content_hash=? AND r.content_hash=q.content_hash
                          AND q.status='ENQUEUED' AND q.platform='PUBLICATION_MQ' AND q.external_id IS NULL
                          AND w.run_id='packaged-direct-onsale' AND w.stage='DONE'
                          AND JSON_UNQUOTE(JSON_EXTRACT(wr.result_json,'$.payload.status'))='ENQUEUED'
                          AND JSON_UNQUOTE(JSON_EXTRACT(wr.result_json,'$.payload.receiptId'))=q.receipt_id
                          AND JSON_UNQUOTE(JSON_EXTRACT(wr.result_json,'$.payload.queueMessageKey'))=q.attempt_id
                          AND a.approval_id=? AND a.owner_user_id=103 AND case_q.status='ENQUEUED'
                          AND t.source_id=? AND q.attempt_id<>case_q.attempt_id
                        """, receipt.path("queueMessageKey").asText(), receipt.path("receiptId").asText(),
                        plan.path("planId").asText(), plan.path("snapshotHash").asText(), draft, currentRevision,
                        ref.path("contentHash").asText(), approved.path("approvalId").asText(), listing);
                System.out.println("PACKAGED_SAME_HOUSE_SALE_AND_CASE_COLD_LEDGER_OK");
                verifyTasks(agent, run, session, publication);
                System.out.println("PACKAGED_SAME_HOUSE_ORIGINAL_TASK_HISTORY_COLD_OK");
            }
            expect(agent, 1, """
                    SELECT COUNT(*) FROM agent_supervised_draft_command WHERE run_id=?
                     AND request_id='actual-first-save' AND result_json LIKE ? AND result_json LIKE ?
                    """, run, "%" + draft + "%", "%" + hash + "%");
            if (alternate.isObject()) {
                String alternateDraft = alternate.path("contentId").asText();
                String alternateHash = alternate.path("contentHash").asText();
                String alternateRun = alternate.path("runId").asText();
                if (draft.equals(alternateDraft) || run.equals(alternateRun))
                    throw new AssertionError("同房异工作必须有独立的运行和原稿");
                expect(marketing, 1, """
                        SELECT COUNT(*) FROM marketing_workflow_draft_revision r
                        JOIN marketing_workflow_draft d ON d.content_id=r.content_id
                        WHERE d.content_id=? AND d.owner_user_id=103 AND d.current_revision=1
                          AND r.revision_no=1 AND r.content_hash=? AND d.active_review_task_id IS NULL
                        """, alternateDraft, alternateHash);
                expect(agent, 1, """
                        SELECT COUNT(*) FROM agent_supervised_draft_workflow
                        WHERE run_id=? AND actor_id='103' AND session_id=?
                        """, alternateRun, session);
                expect(agent, 1, """
                        SELECT COUNT(*) FROM agent_supervised_draft_command WHERE run_id=?
                          AND request_id=? AND result_json LIKE ? AND result_json LIKE ?
                        """, alternateRun, alternate.path("requestId").asText(), "%" + alternateDraft + "%", "%" + alternateHash + "%");
            }
            if (pending != null) {
                // 独立真实待办不能放过额外写入；只容许夹具明确建立的这一个稿头和原待办。
                var pendingDraft = pending.path("draft");
                expect(marketing, 1, """
                        SELECT COUNT(*) FROM marketing_workflow_draft d
                        JOIN marketing_workflow_draft_revision v ON v.content_id=d.content_id AND v.revision_no=d.current_revision
                        JOIN marketing_workflow_draft_task t ON t.task_id=d.active_review_task_id AND t.owner_user_id=d.owner_user_id
                        WHERE d.content_id=? AND d.owner_user_id=103 AND d.current_revision=? AND v.content_hash=?
                          AND t.stage='REVIEW'
                        """,pendingDraft.path("contentId").asText(),pendingDraft.path("revision").asLong(),
                        pendingDraft.path("contentHash").asText());
                expect(agent,1,"""
                        SELECT COUNT(*) FROM agent_supervised_draft_command c
                        JOIN agent_supervised_draft_workflow r ON r.run_id=c.run_id
                        WHERE r.run_id='compat-rollback-pending' AND r.actor_id='103' AND r.session_id=?
                          AND c.request_id='compat-pending-submit' AND c.result_json LIKE ?
                        """,session,"%"+pending.path("id").asText()+"%");
                System.out.println("PACKAGED_ROLLBACK_COMPAT_PENDING_LEDGER_OK");
            }
            expect(memory, 1, "SELECT COUNT(*) FROM session_shared_memory");
            expect(memory, 1, "SELECT COUNT(*) FROM session_shared_memory WHERE session_id=? AND user_id='103' AND deleted=0", session);
        }
        System.out.println("PACKAGED_REAL_AGENT_SAVE_LEDGER_OK");
    }

    private static void verifyTasks(Connection agent, String run, String session, JsonNode verified) throws Exception {
        var plan = verified.path("plan");
        var receipt = verified.path("receipt");
        var proof = verified.path("taskEvidence");
        var waiting = proof.at("/draft/waiting");
        var decided = proof.at("/draft/decided");
        var source = plan.at("/approvedDraft/draft/ref");
        var oldApproval = waiting.path("approvalId");
        if (!"WAITING_HUMAN".equals(waiting.path("status").asText()) || !oldApproval.isTextual()
                || !"APPROVED".equals(decided.path("status").asText()) || decided.hasNonNull("approvalId")
                || !source.equals(waiting.at("/draft/ref")) || !source.equals(decided.at("/draft/ref"))) {
            throw new AssertionError("暖态受审事实未绑定同一稿版");
        }
        // 冷读取原客户命令和实际域调用，不从新版工作流状态合成旧待办或批准。
        var submit = loadJson(agent, """
                SELECT result_json FROM agent_supervised_draft_command
                WHERE run_id=? AND request_id='onsale-submit-one-image'
                """, run);
        var decision = loadJson(agent, """
                SELECT result_json FROM agent_supervised_draft_command
                WHERE run_id=? AND request_id='onsale-review-approve'
                """, run);
        equal(waiting, submit);
        equal(decided, decision);
        expect(agent, 1, """
                SELECT COUNT(*) FROM agent_supervised_draft_workflow
                WHERE run_id=? AND actor_id='103' AND session_id=? AND approval_id IS NULL
                  AND approval_expires_ms IS NULL AND active_request_id IS NULL
                """, run, session);
        var signedDecision = loadJson(agent, """
                SELECT request_json FROM agent_supervised_draft_exchange
                WHERE run_id=? AND request_id='onsale-review-approve'
                  AND JSON_UNQUOTE(JSON_EXTRACT(request_json,'$.payload.decision'))='APPROVE'
                """, run);
        equal(oldApproval, signedDecision.at("/payload/approvalId"));
        equal(proof.at("/draft/subject"), signedDecision.at("/payload/subject"));

        String pubRun = "packaged-direct-onsale";
        var preparation = loadJson(agent, """
                SELECT response_json FROM agent_supervised_publication_command
                WHERE run_id=? AND request_id='onsale-prepare-exact'
                """, pubRun);
        if (!"WAITING_HUMAN".equals(preparation.path("status").asText())) {
            throw new AssertionError("原计划准备必须确实等待确认");
        }
        equal(plan, preparation.at("/payload/view"));
        var publication = loadJson(agent, """
                SELECT response_json FROM agent_supervised_publication_command
                WHERE run_id=? AND request_id='onsale-explicit-publish'
                """, pubRun);
        equal(receipt, publication.path("payload"));
        var publishClick = loadJson(agent, """
                SELECT outbound_json FROM agent_supervised_publication_command
                WHERE run_id=? AND request_id='onsale-explicit-publish'
                """, pubRun);
        equal(proof.at("/planApproval/approvalId"), publishClick.at("/payload/approvalId"));
        equal(preparation.at("/payload/subject"), publishClick.at("/payload/subject"));
        equal(preparation.at("/payload/challengeId"), publishClick.at("/payload/challengeId"));
        var state = loadJson(agent, """
                SELECT state_json FROM agent_supervised_publication_workflow
                WHERE run_id=? AND actor_id='103' AND session_id=? AND active_request_id IS NULL
                """, pubRun, session);
        equal(plan, state.path("plan"));
        equal(publication, state.path("outcome"));
    }

    private static JsonNode loadJson(Connection db, String sql, String... keys) throws Exception {
        try (var query = db.prepareStatement(sql)) {
            for (int i = 0; i < keys.length; i++) query.setString(i + 1, keys[i]);
            try (var rows = query.executeQuery()) {
                if (!rows.next()) throw new AssertionError("缺少原任务历史");
                var json = JSON.readTree(rows.getString(1));
                if (json == null || rows.next()) throw new AssertionError("原任务历史不唯一");
                return json;
            }
        }
    }

    private static void equal(JsonNode expected, JsonNode actual) {
        if (expected.isMissingNode() || expected.isNull() || !expected.equals(actual)) {
            throw new AssertionError("原任务历史的确切版本、审批或回执不符");
        }
    }

    private static Connection open(String url, String reader, String secretName) throws SQLException {
        var nativeMysql = url.startsWith("jdbc:mysql:");
        var db = DriverManager.getConnection(url, nativeMysql ? reader : "sa",
                nativeMysql ? System.getenv(secretName) : "");
        db.setReadOnly(true);
        return db;
    }

    private static void expect(Connection db, int expected, String sql, Object... values) throws SQLException {
        try (var statement = db.prepareStatement(sql)) {
            for (int i = 0; i < values.length; i++) statement.setObject(i + 1, values[i]);
            try (var result = statement.executeQuery()) {
                if (!result.next() || result.getInt(1) != expected) throw new AssertionError("实际保存台账不符合预期");
            }
        }
    }
}
