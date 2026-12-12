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
        int runs = alternate.isObject() ? 2 : 1;
        try (var marketing = open(args[1], "bk_sale_reader", "BK_SALE_MYSQL_READ_PW");
                var agent = open(args[2], "bk_sale_agent_reader", "BK_SALE_AGENT_MYSQL_READ_PW");
                var memory = open(args[3], "bk_sale_memory_reader", "BK_SALE_MEMORY_MYSQL_READ_PW")) {
            // 审查真实 SAVE 写出的业务唯一值，不能用 HTTP 200 或预置稿件代替。
            expect(marketing, runs, "SELECT COUNT(*) FROM marketing_workflow_draft");
            expect(marketing, runs, "SELECT COUNT(*) FROM marketing_workflow_draft_revision");
            expect(marketing, 0, "SELECT COUNT(*) FROM marketing_workflow_draft_approval");
            var sql = """
                    SELECT r.draft_json,r.listing_snapshot_json FROM marketing_workflow_draft_revision r
                    JOIN marketing_workflow_draft d ON d.content_id=r.content_id
                    WHERE d.content_id=? AND d.owner_user_id=103 AND d.current_revision=1
                      AND r.revision_no=1 AND r.content_hash=? AND d.active_review_task_id IS NULL
                    """;
            try (var p = marketing.prepareStatement(sql)) {
                p.setString(1, draft); p.setString(2, hash);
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
            expect(agent, runs, "SELECT COUNT(*) FROM agent_supervised_draft_command");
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
            expect(memory, 1, "SELECT COUNT(*) FROM session_shared_memory");
            expect(memory, 1, "SELECT COUNT(*) FROM session_shared_memory WHERE session_id=? AND user_id='103' AND deleted=0", session);
        }
        System.out.println("PACKAGED_REAL_AGENT_SAVE_LEDGER_OK");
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
