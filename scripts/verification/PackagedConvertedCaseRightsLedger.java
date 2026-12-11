import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;

class PackagedConvertedCaseRightsLedger {
    public static void main(String[] args) throws Exception {
        var expected = new ObjectMapper().readTree(Path.of(args[1]).toFile());
        try (var db = DriverManager.getConnection(args[0],
                args[0].startsWith("jdbc:mysql:") ? "bk_sale_reader" : "sa",
                args[0].startsWith("jdbc:mysql:") ? System.getenv("BK_SALE_MYSQL_READ_PW") : "")) {
            db.setReadOnly(true);
            exact(db, 1, "SELECT COUNT(*) FROM marketing_case_body_right");
            exact(db, 1, "SELECT COUNT(*) FROM marketing_publication_right");
            exact(db, 1, "SELECT COUNT(*) FROM marketing_case_final_approval");
            // 从原稿及真实过户版本串到冻结包、正文/图片用权和终审，不把各自独立的成功拼接。
            exact(db, 1, """
                    SELECT COUNT(*) FROM marketing_case_final_approval f
                    JOIN marketing_department_channel c ON c.account_id=f.account_id AND c.binding_version=f.binding_version
                    JOIN marketing_case_body_right b ON b.right_id=f.body_right_id
                    JOIN marketing_publication_right i ON i.right_id=f.image_right_id
                    JOIN marketing_trade_draft_sale_origin o ON o.draft_id=f.draft_id AND o.actor_user_id=f.owner_user_id
                    JOIN marketing_trade_draft_revision r ON r.draft_id=f.draft_id AND r.revision=f.revision
                    WHERE f.decision_id=? AND f.draft_id=? AND f.packet_id=? AND f.preview_hash=? AND f.revision=?
                      AND b.right_id=? AND i.right_id=? AND o.legacy_content_id=? AND o.legacy_revision=1
                      AND r.source_id=? AND r.listing_version='listing-v2' AND r.basis_ref=?
                      AND f.owner_user_id=103 AND f.reviewer_user_id=108 AND c.department_id=81 AND f.account_id=7
                      AND b.reviewer_user_id=108 AND i.approved_by=108
                      AND b.draft_id=f.draft_id AND i.content_id=f.draft_id
                      AND b.revision=f.revision AND i.content_revision=f.revision
                      AND b.body_hash=f.body_hash AND i.content_hash=f.frozen_hash AND f.basis_ref=r.basis_ref
                      AND b.account_id=f.account_id AND i.account_id=f.account_id
                      AND b.binding_version=f.binding_version AND i.binding_version=f.binding_version
                    """, expected.path("decision").asText(), expected.path("draftId").asText(),
                    expected.path("packetId").asText(), expected.path("previewSha256").asText(),
                    expected.path("revision").asLong(), expected.path("body").asText(), expected.path("image").asText(),
                    expected.path("origin").asText(), expected.path("listingId").asText(), expected.path("caseBasis").asText());
            var queue = expected.path("queueReceipt");
            exact(db, queue.isObject() ? 1 : 0, "SELECT COUNT(*) FROM marketing_publication_delivery_attempt");
            if (queue.isObject()) {
                exact(db, 1, """
                        SELECT COUNT(*) FROM marketing_publication_delivery_attempt a
                        JOIN marketing_case_final_approval f ON f.decision_id=a.plan_id
                        WHERE a.attempt_id=? AND a.receipt_id=? AND a.status='ENQUEUED'
                          AND a.platform='PUBLICATION_MQ' AND a.external_id IS NULL
                          AND a.content_id=f.draft_id AND a.content_revision=f.revision AND f.decision_id=?
                        """, queue.path("queueMessageKey").asText(), queue.path("receiptId").asText(),
                        expected.path("decision").asText());
            }
        }
        System.out.println("PACKAGED_CONVERTED_CASE_RIGHTS_LEDGER_OK");
    }

    private static void exact(Connection db, int expected, String sql, Object... values) throws Exception {
        try (var statement = db.prepareStatement(sql)) {
            for (int i = 0; i < values.length; i++) statement.setObject(i + 1, values[i]);
            try (var rows = statement.executeQuery()) {
                if (!rows.next() || rows.getInt(1) != expected) throw new AssertionError("转换稿用权台账与实际回执不一致");
            }
        }
    }
}
