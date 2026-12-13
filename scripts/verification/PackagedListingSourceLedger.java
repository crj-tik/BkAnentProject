import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;

class PackagedListingSourceLedger {
    public static void main(String[] args) throws Exception {
        var report = Files.readAllLines(Path.of(args[1]));
        var approved = report.stream().filter(line -> line.startsWith("LISTING_APPROVED ")).findFirst().orElseThrow().split(" ");
        long id = Long.parseLong(approved[1]);
        String reviewId = approved[3].substring("review=".length());
        try (var db = DriverManager.getConnection(args[0],
                args[0].startsWith("jdbc:mysql:") ? "bk_sale_listing_reader" : "sa",
                args[0].startsWith("jdbc:mysql:") ? System.getenv("BK_SALE_LISTING_MYSQL_READ_PW") : "")) {
            db.setReadOnly(true);
            var alternatives = report.stream().filter(line -> line.startsWith("PACKAGED_CASE_ALTERNATIVES_CURRENT_SCOPE_OK "))
                    .findFirst().map(line -> line.split(" ")).orElse(null);
            exact(db, alternatives == null ? 1 : 5, "SELECT COUNT(*) FROM listing_info");
            if (alternatives != null) {
                var selection = report.stream().filter(line -> line.startsWith("PACKAGED_CASE_SELECTION_CURRENT_APPOINTMENTS_OK "))
                        .findFirst().map(line -> line.split(" ")).orElse(null);
                if (selection != null && (!selection[1].equals(alternatives[1]) || !"2".equals(selection[2]))) {
                    throw new AssertionError("预约必须指向本次实际推荐的新房与最新版本");
                }
                exact(db, selection == null ? 0 : 1, "SELECT COUNT(*) FROM listing_viewing_appointment");
                exact(db, selection == null ? 0 : 1, "SELECT COUNT(*) FROM listing_temporary_viewing_appointment");
                // 同区候选必须是已核验的新房，异区对照也真实在售，不能靠过滤后的假夹具。
                exact(db, 1, """
                        SELECT COUNT(*) FROM listing_info c JOIN listing_info src ON src.id=?
                        WHERE c.id=? AND c.id<>src.id AND c.status='ON_SALE' AND c.district_code=src.district_code
                          AND c.version=2 AND c.owner_user_id=103
                        """, id, Long.parseLong(alternatives[1]));
                exact(db, 1, """
                        SELECT COUNT(*) FROM listing_info c JOIN listing_info src ON src.id=?
                        WHERE c.id=? AND c.status='ON_SALE' AND c.district_code<>src.district_code
                          AND c.version=1 AND c.owner_user_id=103
                        """, id, Long.parseLong(alternatives[2]));
                exact(db, 1, """
                        SELECT COUNT(*) FROM listing_info c JOIN listing_info src ON src.id=?
                        WHERE c.id=? AND c.status='ON_SALE' AND c.district_code=src.district_code
                          AND c.version=1 AND c.owner_user_id=105
                        """, id, Long.parseLong(alternatives[3]));
                exact(db, 1, """
                        SELECT COUNT(*) FROM listing_info c JOIN listing_info src ON src.id=?
                        WHERE c.id=? AND c.status='PENDING_REVIEW' AND c.district_code=src.district_code
                          AND c.version=0 AND c.owner_user_id=103
                        """, id, Long.parseLong(alternatives[4]));
            }
            // 登记、批准与调价必须指向同一房源，批准回执不能被后续调价改写。
            exact(db, 1, """
                    SELECT COUNT(*) FROM listing_info l
                    JOIN listing_application_review r ON r.listing_id=l.id
                    JOIN listing_correction_record c ON c.listing_id=l.id
                    WHERE l.id=? AND r.review_id=? AND l.owner_user_id=103 AND l.owner_customer_id=70001
                      AND l.status='ON_SALE' AND l.version=2 AND l.asking_price_yuan=?
                      AND r.reviewer_user_id=102 AND r.resulting_version=1 AND r.decision='APPROVE'
                      AND c.operator_user_id=103 AND c.previous_version=1 AND c.resulting_version=2
                    """, id, reviewId, new BigDecimal("9600000.01"));
            exact(db, 1, """
                    SELECT COUNT(*) FROM listing_price_record
                    WHERE listing_id=? AND operator_user_id=103 AND old_price_yuan=? AND new_price_yuan=?
                    """, id, new BigDecimal("9500000.00"), new BigDecimal("9600000.01"));
            var transfer = report.stream().filter(line -> line.startsWith("PACKAGED_REAL_COMPLETED_CASE_OK ")).findFirst().orElseThrow().split(" ");
            String completion = transfer[1];
            var confirmed = record(report, "PACKAGED_REAL_DUAL_CONFIRMATIONS_OK ");
            var signing = record(report, "PACKAGED_REAL_DUAL_REGISTRATION_OK ");
            var approval = record(report, "PACKAGED_REAL_SIGNING_APPROVAL_OK ");
            exact(db, 1, "SELECT COUNT(*) FROM listing_transfer_completion");
            exact(db, 1, """
                    SELECT COUNT(*) FROM listing_transfer_completion t
                    JOIN listing_transfer_submission e ON t.submission_id=e.submission_id
                    JOIN listing_signing_approval a ON t.approval_id=a.approval_id
                    JOIN listing_signing_registration q ON t.signing_id=q.signing_id
                    JOIN listing_signing_collaboration_registration r ON t.signing_id=r.signing_id
                    JOIN listing_signing_buyer_confirmation b ON r.collaboration_id=b.collaboration_id
                    JOIN listing_signing_seller_confirmation s ON r.collaboration_id=s.collaboration_id
                    WHERE t.listing_id=? AND t.completion_id=? AND e.signing_id=t.signing_id
                      AND t.signing_id=? AND q.initial_hold_id=? AND a.approval_id=? AND r.collaboration_id=?
                      AND e.actor_user_id=103 AND t.actor_user_id=107 AND a.actor_user_id=106
                      AND b.buyer_user_id=105 AND s.seller_user_id=103 AND t.evidence_revision=2
                    """, id, completion, signing[1], signing[2], approval[1], confirmed[1]);
        }
        var draft = report.stream().filter(line -> line.startsWith("PACKAGED_REAL_COMPLETED_CASE_DRAFT_OK "))
                .findFirst().orElseThrow().split(" ");
        try (var db = DriverManager.getConnection(args[2],
                args[2].startsWith("jdbc:mysql:") ? "bk_sale_reader" : "sa",
                args[2].startsWith("jdbc:mysql:") ? System.getenv("BK_SALE_MYSQL_READ_PW") : "")) {
            db.setReadOnly(true);
            // 错版本和跨账号均不能多写；只有一份原案私稿，未声称在售来路。
            var independent = report.stream().filter(line -> line.startsWith("PACKAGED_CASE_GROUP_LOSS_SECOND_DRAFT_ACK "))
                    .findFirst().map(line -> line.split(" ")).orElse(null);
            var restored = args.length == 4 ? new ObjectMapper().readTree(Path.of(args[3]).toFile()) : null;
            // 冷读基线只增加实际回切写成的稿，不忽略重放或跨账号留下的额外记录。
            int extra = (independent == null ? 0 : 1) + (restored == null ? 0 : 1);
            exact(db, 2 + extra, "SELECT COUNT(*) FROM marketing_trade_draft");
            if (independent != null) {
                exact(db, 1, "SELECT COUNT(*) FROM marketing_trade_draft WHERE draft_id=? AND current_revision=1 AND actor_user_id=103",
                        independent[1]);
            }
            if (restored != null) {
                exact(db, 1, """
                        SELECT COUNT(*) FROM marketing_trade_draft d
                        JOIN marketing_trade_draft_revision r ON r.draft_id=d.draft_id AND r.revision=d.current_revision
                        WHERE d.draft_id=? AND d.current_revision=1 AND d.actor_user_id=103 AND d.source_id=?
                          AND r.request_id=?
                        """, restored.path("draftId").asText(), Long.toString(id), restored.path("requestId").asText());
            }
            boolean testedCorrection = report.contains("PACKAGED_CASE_MANUAL_FINDINGS_REVISIONS_OK 3")
                    && report.contains("PACKAGED_CASE_UNCHANGED_RETURNED_COMBINATION_BLOCKED");
            int conversionRevisions = testedCorrection ? 5 : 1;
            int standaloneRevisions = report.contains("PACKAGED_CASE_GROUP_MANUAL_RETURN_RECEIPT_OK") ? 3 : 1;
            exact(db, standaloneRevisions + conversionRevisions + extra, "SELECT COUNT(*) FROM marketing_trade_draft_revision");
            exact(db, 1, "SELECT COUNT(*) FROM marketing_trade_draft WHERE draft_id=? AND current_revision=?",
                    draft[1], standaloneRevisions);
            var origin = report.stream().filter(line -> line.startsWith("PACKAGED_REAL_CASE_CONVERTED_FROM_SEEDED_SALE_OK ")
                    || line.startsWith("PACKAGED_CASE_CONVERTED_FROM_REAL_SALE_OK "))
                    .findFirst().orElseThrow().split(" ");
            var publishedOrigin = report.stream().filter(line -> line.startsWith("PACKAGED_SAME_HOUSE_APPROVED_ORIGIN "))
                    .findFirst().map(line -> line.split(" ")).orElse(null);
            long originRevision = publishedOrigin == null ? 1 : Long.parseLong(publishedOrigin[2]);
            if (publishedOrigin != null && (!origin[2].equals(publishedOrigin[1]) || originRevision <= 1)) {
                throw new AssertionError("同房成交转换必须沿用原在售工作里实际入队的确切版本");
            }
            var groupedOrigin = report.stream().filter(line -> line.startsWith("PACKAGED_CASE_GROUP_CONVERTED_FROM_REAL_SALE_OK "))
                    .findFirst().map(line -> line.split(" ")).orElse(null);
            exact(db, groupedOrigin == null ? 1 : 2, "SELECT COUNT(*) FROM marketing_trade_draft_sale_origin");
            if (groupedOrigin != null) {
                // 两份转换草稿各自独立，但原任务只读同一个真实来源及确切修订。
                if (!draft[1].equals(groupedOrigin[1]) || !origin[2].equals(groupedOrigin[2])) {
                    throw new AssertionError("双图待办的转换稿没有绑定到同一个在售任务");
                }
                exact(db, 1, """
                        SELECT COUNT(*) FROM marketing_trade_draft_sale_origin o
                        JOIN marketing_trade_image_group_submission s ON s.draft_id=o.draft_id AND s.actor_user_id=o.actor_user_id
                        WHERE o.draft_id=? AND o.legacy_content_id=? AND o.legacy_revision=1
                          AND s.revision=1 AND s.actor_user_id=103
                        """, groupedOrigin[1], origin[2]);
            }
            exact(db, 1, "SELECT COUNT(*) FROM marketing_trade_draft WHERE draft_id=? AND current_revision=?",
                    origin[1], conversionRevisions);
            exact(db, 1, """
                    SELECT COUNT(*) FROM marketing_trade_draft_sale_origin o
                    JOIN marketing_trade_draft_revision c ON o.draft_id=c.draft_id
                    WHERE o.draft_id=? AND o.legacy_content_id=? AND o.legacy_revision=?
                      AND o.actor_user_id=103 AND c.revision=1 AND c.listing_version='listing-v2' AND c.basis_ref=?
                    """, origin[1], origin[2], originRevision, draft[3]);
            exact(db, 1, """
                    SELECT COUNT(*) FROM marketing_trade_draft_revision
                    WHERE draft_id=? AND source_system='legacy-local' AND source_id=?
                      AND actor_user_id=103 AND revision=1 AND listing_version='listing-v2'
                      AND marketing_use='COMPLETED_CASE' AND basis_ref=? AND content_digest=?
                    """, draft[1], Long.toString(id), draft[3], java.util.HexFormat.of().parseHex(draft[2]));
        }
        System.out.println("PACKAGED_LISTING_SOURCE_LEDGER_OK");
    }

    private static String[] record(java.util.List<String> report, String prefix) {
        return report.stream().filter(line -> line.startsWith(prefix)).findFirst().orElseThrow().split(" ");
    }

    private static void exact(Connection db, int expected, String sql, Object... values) throws Exception {
        try (var statement = db.prepareStatement(sql)) {
            for (int i = 0; i < values.length; i++) statement.setObject(i + 1, values[i]);
            try (var rows = statement.executeQuery()) {
                if (!rows.next() || rows.getInt(1) != expected) throw new AssertionError("源头台账与接口回执不符");
            }
        }
    }
}
