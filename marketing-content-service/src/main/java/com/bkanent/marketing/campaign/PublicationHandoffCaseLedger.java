package com.bkanent.marketing.campaign;

import static com.bkanent.marketing.campaign.PublicationHandoffQueueLedger.State;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;

/** 从真实单图或双图终审和队列账源读取，不创建在售式准备计划。 */
public final class PublicationHandoffCaseLedger {
    private static final int LIMIT = 500;
    private static final String SQL = """
            WITH decisions AS (
                SELECT f.decision_id,f.account_id,f.binding_version,f.owner_user_id,
                       c.draft_id,c.revision,c.group_id AS package_id,c.group_hash,c.content_digest,
                       NULL AS frozen_hash,NULL AS body_hash,NULL AS wanted_preview,NULL AS stored_preview,
                       NULL AS wanted_basis,v.basis_ref AS stored_basis,v.source_system,v.source_id,v.listing_version,'GROUP' AS image_mode
                FROM marketing_trade_image_group_final_approval f
                JOIN marketing_trade_image_group_confirmation c ON c.confirmation_id=f.confirmation_id
                  AND c.actor_user_id=f.owner_user_id
                JOIN marketing_trade_image_group_evidence g ON g.group_id=c.group_id AND g.draft_id=c.draft_id
                  AND g.actor_user_id=c.actor_user_id AND g.revision=c.revision AND g.group_hash=c.group_hash
                JOIN marketing_trade_draft_revision v ON v.draft_id=c.draft_id AND v.revision=c.revision
                  AND v.actor_user_id=c.actor_user_id AND v.marketing_use='COMPLETED_CASE' AND v.content_digest=c.content_digest
                WHERE f.owner_user_id=? AND f.reviewer_user_id<>f.owner_user_id
                UNION ALL
                SELECT f.decision_id,f.account_id,f.binding_version,f.owner_user_id,
                       f.draft_id,f.revision,f.packet_id,NULL,v.content_digest,
                       f.frozen_hash,f.body_hash,f.preview_hash,p.preview_hash,f.basis_ref,v.basis_ref,v.source_system,v.source_id,v.listing_version,'SINGLE'
                FROM marketing_case_final_approval f
                JOIN marketing_trade_image_review_packet p ON p.packet_id=f.packet_id AND p.draft_id=f.draft_id
                  AND p.actor_user_id=f.owner_user_id AND p.revision=f.revision
                JOIN marketing_trade_draft_revision v ON v.draft_id=f.draft_id AND v.revision=f.revision
                  AND v.actor_user_id=f.owner_user_id AND v.marketing_use='COMPLETED_CASE'
                WHERE f.owner_user_id=? AND f.reviewer_user_id<>f.owner_user_id
            )
            SELECT * FROM (
                SELECT f.*,NULL AS attempt_id,NULL AS receipt_id,NULL AS attempt_version,
                       NULL AS lease_expires_at,NULL AS attempt_hash,NULL AS snapshot_hash,NULL AS plan_version,
                       NULL AS task_id,NULL AS message_id,1 AS attempt_matches,'WAITING_RECHECK' AS work_state
                FROM decisions f
                JOIN marketing_department_channel ch ON ch.account_id=f.account_id
                  AND ch.binding_version=f.binding_version AND ch.active=1 AND ch.department_id=?
                JOIN marketing_trade_draft d ON d.draft_id=f.draft_id AND d.actor_user_id=f.owner_user_id
                  AND d.current_revision=f.revision AND d.marketing_use='COMPLETED_CASE'
                WHERE NOT EXISTS (SELECT 1 FROM marketing_publication_delivery_attempt a
                      WHERE a.platform=? AND a.account_id=f.account_id AND a.content_id=f.draft_id) %s
                UNION ALL
                SELECT f.*,a.attempt_id,a.receipt_id,a.attempt_version,a.lease_expires_at,a.content_hash,a.snapshot_hash,a.plan_version,a.task_id,a.message_id,
                       CASE WHEN f.owner_user_id=a.actor_user_id AND f.account_id=a.account_id
                             AND f.binding_version=a.binding_version AND f.draft_id=a.content_id
                             AND f.revision=a.content_revision THEN 1 ELSE 0 END,
                       CASE WHEN a.status='CLAIMED' AND a.lease_expires_at>COALESCE(CAST(? AS DATETIME(6)),CURRENT_TIMESTAMP(6))
                            THEN 'DISPATCH_IN_PROGRESS' ELSE 'QUEUE_OUTCOME_UNKNOWN' END
                FROM marketing_publication_delivery_attempt a
                JOIN decisions f ON f.decision_id=a.plan_id
                WHERE a.actor_user_id=? AND a.department_id=? AND a.platform=?
                  AND (a.status='CLAIMED' OR (a.status='OUTCOME_UNKNOWN' AND a.recorded_at IS NOT NULL)) %s
            ) work
            ORDER BY account_id,draft_id,image_mode,decision_id,attempt_id
            LIMIT ?
            """;

    private static final String INVENTORY_SQL = SQL.formatted("", "");
    private static final String RECEIPT_SQL = SQL.formatted("AND f.account_id=? AND f.draft_id=?",
            "AND a.account_id=? AND a.content_id=?");

    private static final String SINGLE_IMAGES = """
            SELECT c.image_uuid,c.image_revision,c.image_hash,f.image_right_id AS right_id
            FROM marketing_case_final_approval f
            JOIN marketing_trade_image_review_packet p ON p.packet_id=f.packet_id AND p.draft_id=f.draft_id
              AND p.actor_user_id=f.owner_user_id AND p.revision=f.revision
            JOIN marketing_trade_image_candidate c ON c.candidate_id=p.candidate_id AND c.draft_id=f.draft_id
              AND c.revision=f.revision AND c.actor_user_id=f.owner_user_id AND c.marketing_use='COMPLETED_CASE'
            WHERE f.decision_id=?
            """;
    private static final String GROUP_IMAGES = """
            SELECT i.image_uuid,i.image_revision,i.image_hash,
                   CASE WHEN slots.part_pos=1 THEN f.first_image_right_id ELSE f.second_image_right_id END AS right_id
            FROM marketing_trade_image_group_final_approval f
            JOIN marketing_trade_image_group_confirmation c ON c.confirmation_id=f.confirmation_id
              AND c.actor_user_id=f.owner_user_id
            JOIN marketing_trade_image_group_evidence g ON g.group_id=c.group_id AND g.draft_id=c.draft_id
              AND g.revision=c.revision AND g.actor_user_id=c.actor_user_id AND g.group_hash=c.group_hash
              AND g.preview_a_hash=c.preview_a_hash AND g.preview_b_hash=c.preview_b_hash
            CROSS JOIN (SELECT 1 AS part_pos UNION ALL SELECT 2) slots
            JOIN marketing_trade_image_candidate i
              ON i.candidate_id=CASE WHEN slots.part_pos=1 THEN g.candidate_a_id ELSE g.candidate_b_id END
              AND i.draft_id=c.draft_id AND i.revision=c.revision AND i.actor_user_id=c.actor_user_id
              AND i.marketing_use='COMPLETED_CASE'
            WHERE f.decision_id=?
            ORDER BY slots.part_pos
            """;

    private PublicationHandoffCaseLedger() { }

    public static List<Item> read(JdbcTemplate jdbc, long actor, long department) {
        return read(jdbc, actor, department, null);
    }

    public static List<Item> read(JdbcTemplate jdbc, long actor, long department, Instant leaseAt) {
        if (actor < 1 || department < 1) throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        String platform = VerifiedPublicationPort.Queue.LEDGER_PLATFORM;
        // 同语句读当前终审与原投递回执；占用按终审绑定，不从任务编号猜。
        var items = groups(jdbc.query(INVENTORY_SQL, PublicationHandoffCaseLedger::row,
                actor, actor, department, platform, leaseAt == null ? null : Timestamp.from(leaseAt),
                actor, department, platform, LIMIT + 1));
        // 已有成交用图的未结原尝试若缺终审关联，是证据不全，不可偷偷从待交接盘点中消失。
        var actual = jdbc.queryForList("""
                SELECT a.attempt_id FROM marketing_publication_delivery_attempt a
                WHERE a.actor_user_id=? AND a.department_id=? AND a.platform=?
                  AND (a.status='CLAIMED' OR (a.status='OUTCOME_UNKNOWN' AND a.recorded_at IS NOT NULL))
                  AND EXISTS (SELECT 1 FROM marketing_publication_delivery_use u
                              WHERE u.attempt_id=a.attempt_id AND u.purpose='TRADE_COMPLETED_CASE')
                ORDER BY a.attempt_id LIMIT ?
                """, String.class, actor, department, platform, LIMIT + 1);
        var projected = items.stream().filter(i -> i.attempt() != null).map(i -> i.attempt().messageKey())
                .collect(java.util.stream.Collectors.toSet());
        if (actual.size() > LIMIT || !projected.containsAll(actual)) throw unavailable();
        return items;
    }

    public static java.util.Optional<String> waitingReceiptSubject(Item item) {
        if (item.state() != State.WAITING_RECHECK || item.attempt() != null || item.decisions().size() != 1
                || item.transferSource() == null || !VerifiedPublicationPort.Queue.LEDGER_PLATFORM.equals(item.target().platform())) {
            return java.util.Optional.empty();
        }
        var decision = item.decisions().get(0);
        // 保留终审原键的类型前缀，双图事项不会与同 UUID 的单图或 MQ 回执混用。
        String prefix = decision.mode() == ImageMode.GROUP ? "mgd-" : "";
        return decision.decisionId().matches(prefix + "[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")
                ? java.util.Optional.of(decision.decisionId()) : java.util.Optional.empty();
    }

    public static boolean lockCurrentWaitingReceipt(JdbcTemplate jdbc, long actor, long department, Item frozen) {
        if (waitingReceiptSubject(frozen).isEmpty()
                || !Integer.valueOf(java.sql.Connection.TRANSACTION_SERIALIZABLE).equals(
                        org.springframework.transaction.support.TransactionSynchronizationManager.getCurrentTransactionIsolationLevel())
                || !org.springframework.transaction.support.TransactionSynchronizationManager.hasResource(jdbc.getDataSource())) return false;
        var target = frozen.target();
        var decision = frozen.decisions().get(0);
        // 按原投递顺序锁账号、部门绑定、原发布委托，再锁稿头和同一逻辑目标，避免逆序争抢。
        if (!jdbc.queryForList("""
                SELECT id FROM marketing_campaign_account
                WHERE id=? AND platform='XIAOHONGSHU' AND data_mode='REAL' AND active=1 FOR UPDATE
                """, Long.class, target.accountId()).equals(List.of(target.accountId()))
                || !jdbc.queryForList("""
                SELECT account_id FROM marketing_department_channel
                WHERE account_id=? AND department_id=? AND binding_version=? AND active=1 FOR UPDATE
                """, Long.class, target.accountId(), department, decision.bindingVersion()).equals(List.of(target.accountId()))
                || !jdbc.queryForList("""
                SELECT actor_user_id FROM marketing_department_channel_grant
                WHERE account_id=? AND actor_user_id=? AND operation='PUBLISH' AND binding_version=? AND active=1 FOR UPDATE
                """, Long.class, target.accountId(), actor, decision.bindingVersion()).equals(List.of(actor))
                || !jdbc.queryForList("""
                SELECT draft_id FROM marketing_trade_draft
                WHERE draft_id=? AND actor_user_id=? AND current_revision=? FOR UPDATE
                """, String.class, target.contentId(), actor, decision.draftRevision()).equals(List.of(target.contentId()))
                || !jdbc.queryForList("""
                SELECT attempt_id FROM marketing_publication_delivery_attempt
                WHERE platform=? AND account_id=? AND content_id=? FOR UPDATE
                """, String.class, target.platform(), target.accountId(), target.contentId()).isEmpty()) return false;
        var now = java.util.Objects.requireNonNull(jdbc.queryForObject("SELECT CURRENT_TIMESTAMP(6)", Timestamp.class));
        var live = groups(jdbc.query(RECEIPT_SQL, PublicationHandoffCaseLedger::row, actor, actor, department,
                target.platform(), target.accountId(), target.contentId(), now, actor, department, target.platform(),
                target.accountId(), target.contentId(), LIMIT + 1));
        return live.equals(List.of(frozen)) && PublicationHandoffBeforeSend.permitsTransferCheck(jdbc, actor, department,
                now.toInstant().toEpochMilli(), frozen);
    }

    public static java.util.Optional<Item> lockReceiptAttempt(JdbcTemplate jdbc, long actor, long department, Item frozen) {
        if (!signable(frozen) || !PublicationHandoffQueueLedger.lockAttempt(jdbc, actor, department, frozen.attempt())) {
            return java.util.Optional.empty();
        }
        return matchesCurrentReceiptAttempt(jdbc, actor, department, frozen) ? java.util.Optional.of(frozen) : java.util.Optional.empty();
    }

    public static boolean matchesCurrentReceiptAttempt(JdbcTemplate jdbc, long actor, long department, Item frozen) {
        if (!signable(frozen) || !PublicationHandoffQueueLedger.uniqueTargetAttempt(jdbc, frozen.target(), frozen.attempt())) return false;
        var now = java.util.Objects.requireNonNull(jdbc.queryForObject("SELECT CURRENT_TIMESTAMP(6)", Timestamp.class));
        var target = frozen.target();
        var live = groups(jdbc.query(RECEIPT_SQL, PublicationHandoffCaseLedger::row, actor, actor, department,
                target.platform(), target.accountId(), target.contentId(), now, actor, department, target.platform(),
                target.accountId(), target.contentId(), LIMIT + 1));
        return live.size() == 1 && frozen.equals(live.get(0)) && exactCaseImages(jdbc, frozen);
    }

    private static boolean signable(Item item) {
        if (item == null || item.binding() == null || item.decisions().size() != 1
                || !VerifiedPublicationPort.Queue.LEDGER_PLATFORM.equals(item.target().platform())
                || !PublicationHandoffQueueLedger.signableAttempt(item.state(), item.attempt())) return false;
        var frozen = item.binding();
        // 成交首发键在单图、双图间共用；从确切终审关联才识别模式，不用键反推正文或用权。
        return frozen.planVersion() == 1 && frozen.snapshotHash() != null && frozen.snapshotHash().matches("[a-f0-9]{64}")
                && ("trade-case-mq:" + item.target().accountId() + ":" + item.target().contentId()).equals(frozen.taskId())
                && "first-send".equals(frozen.messageId());
    }

    static boolean hasExactFrozenDecisionImages(JdbcTemplate jdbc, Decision decision) {
        boolean group = decision.mode() == ImageMode.GROUP;
        var expected = jdbc.query(group ? GROUP_IMAGES : SINGLE_IMAGES, PublicationHandoffCaseLedger::image,
                decision.decisionId());
        // 双图既要同一冻结组与有序预览，也要不同图位的原图引用；用权是否仍可使用另验。
        if (expected.size() != (group ? 2 : 1)
                || expected.stream().map(ImageUse::uuid).distinct().count() != expected.size()
                || expected.stream().anyMatch(image -> image.version() < 1 || image.uuid() == null
                        || image.hash() == null || !image.hash().matches("[a-f0-9]{64}")
                        || image.right() == null || image.right().isBlank())) return false;
        if (!group) return true;
        // 共享真正的图位摘要算法，互换候选或原许可都不能冒充原有序预览。
        var proofs = jdbc.query("""
                SELECT r.part_position,r.part_hash,
                    CASE WHEN r.part_position=1 THEN g.candidate_a_id ELSE g.candidate_b_id END AS candidate,
                    CASE WHEN r.part_position=1 THEN g.preview_a_hash ELSE g.preview_b_hash END AS preview
                FROM marketing_trade_image_group_final_approval f
                JOIN marketing_trade_image_group_confirmation c ON c.confirmation_id=f.confirmation_id
                JOIN marketing_trade_image_group_evidence g ON g.group_id=c.group_id AND g.group_hash=c.group_hash
                JOIN marketing_trade_image_group_right r ON r.confirmation_id=c.confirmation_id
                    AND r.account_id=f.account_id AND r.binding_version=f.binding_version AND r.purpose='TRADE_COMPLETED_CASE'
                    AND ((r.part_position=1 AND r.right_id=f.first_image_right_id)
                      OR (r.part_position=2 AND r.right_id=f.second_image_right_id))
                WHERE f.decision_id=? ORDER BY r.part_position
                """, (rs, n) -> new FrozenGroupPart(rs.getInt(1), rs.getString(2), rs.getString(3), hex(rs.getBytes(4))),
                decision.decisionId());
        if (proofs.size() != 2) return false;
        for (int i = 0; i < 2; i++) {
            var proof = proofs.get(i);
            var image = expected.get(i);
            if (proof.position() != i + 1 || proof.candidate() == null || !DepartmentPublicationAuthority.frozenGroupImagePart(
                    decision.packageHash(), proof.position(), proof.candidate(), image.uuid(), image.version(),
                    image.hash(), proof.preview()).equals(proof.hash())) return false;
        }
        return true;
    }

    private record FrozenGroupPart(int position, String hash, String candidate, String preview) { }

    private static boolean exactCaseImages(JdbcTemplate jdbc, Item item) {
        var decision = item.decisions().get(0);
        boolean group = decision.mode() == ImageMode.GROUP;
        var expected = jdbc.query(group ? GROUP_IMAGES : SINGLE_IMAGES, PublicationHandoffCaseLedger::image, decision.decisionId());
        var original = jdbc.query("""
                SELECT image_uuid,image_version,image_hash,right_id FROM marketing_publication_delivery_use
                WHERE attempt_id=? AND purpose='TRADE_COMPLETED_CASE' ORDER BY image_uuid LIMIT 3
                """, PublicationHandoffCaseLedger::image, item.attempt().messageKey());
        var count = jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_delivery_use WHERE attempt_id=?",
                Integer.class, item.attempt().messageKey());
        // 双图次序由原组哈希和两个预览锁定；逐图用权再按确切 UUID、版本及许可比对，不用数量替代身份。
        return expected.size() == (group ? 2 : 1) && original.size() == expected.size()
                && Integer.valueOf(expected.size()).equals(count)
                && expected.stream().distinct().count() == expected.size()
                && java.util.Set.copyOf(expected).equals(java.util.Set.copyOf(original));
    }

    private static ImageUse image(ResultSet rs, int ignored) throws SQLException {
        return new ImageUse(rs.getString(1), rs.getLong(2), rs.getString(3), rs.getString(4));
    }

    private static List<Item> groups(List<Row> rows) {
        if (rows.size() > LIMIT) throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        var targets = new LinkedHashMap<PublicationHandoffQueueLedger.Target, List<Row>>();
        for (var row : rows) targets.computeIfAbsent(row.target(), ignored -> new ArrayList<>()).add(row);
        return targets.entrySet().stream().map(e -> group(e.getKey(), e.getValue())).toList();
    }

    private static Row row(ResultSet rs, int n) throws SQLException {
        var mode = ImageMode.valueOf(rs.getString("image_mode"));
        var contentDigest = hex(rs.getBytes("content_digest"));
        String packageHash;
        if (mode == ImageMode.GROUP) {
            packageHash = hex(rs.getBytes("group_hash"));
        } else {
            packageHash = rs.getString("frozen_hash");
            // 单图终审的正文、预览和来源必须与它真正冻结的稿版、图片包吻合。
            if (!contentDigest.equals(rs.getString("body_hash"))
                    || !hex(rs.getBytes("stored_preview")).equals(rs.getString("wanted_preview"))
                    || !rs.getString("stored_basis").equals(rs.getString("wanted_basis"))) throw unavailable();
        }
        if (packageHash == null || !packageHash.matches("[a-f0-9]{64}")) throw unavailable();
        var target = new PublicationHandoffQueueLedger.Target(VerifiedPublicationPort.Queue.LEDGER_PLATFORM,
                rs.getLong("account_id"), rs.getString("draft_id"));
        var state = State.valueOf(rs.getString("work_state"));
        // 来源只补进待确认归档；已有 MQ 回执维持原快照形状和摘要。
        var source = state == State.WAITING_RECHECK ? transferSource(rs) : null;
        var decision = new Decision(rs.getString("decision_id"), rs.getLong("binding_version"), rs.getLong("revision"),
                mode, rs.getString("package_id"), packageHash, contentDigest);
        String key = rs.getString("attempt_id");
        PublicationHandoffQueueLedger.Attempt attempt = null;
        if (key != null) {
            var lease = rs.getTimestamp("lease_expires_at");
            if (rs.getInt("attempt_matches") != 1 || !packageHash.equals(rs.getString("attempt_hash")) || lease == null) throw unavailable();
            attempt = new PublicationHandoffQueueLedger.Attempt(key, rs.getString("receipt_id"),
                    rs.getLong("attempt_version"), lease.toInstant());
        }
        AttemptBinding binding = attempt == null ? null : new AttemptBinding(rs.getLong("plan_version"),
                rs.getString("snapshot_hash"), rs.getString("task_id"), rs.getString("message_id"));
        return new Row(target, decision, state, attempt, binding, source);
    }

    private static TransferSource transferSource(ResultSet rs) throws SQLException {
        if (!"legacy-local".equals(rs.getString("source_system"))) return null;
        String id = rs.getString("source_id"), version = rs.getString("listing_version"), basis = rs.getString("stored_basis");
        if (id == null || !id.matches("[1-9][0-9]{0,18}") || version == null
                || !version.matches("listing-v(?:0|[1-9][0-9]{0,18})")
                || basis == null || !basis.matches("transfer-completion:[a-f0-9]{64}")) return null;
        try {
            return new TransferSource(Long.parseLong(id), Long.parseLong(version.substring("listing-v".length())), basis);
        } catch (NumberFormatException outOfRange) {
            return null;
        }
    }

    private static Item group(PublicationHandoffQueueLedger.Target target, List<Row> rows) {
        var first = rows.get(0);
        if (rows.stream().anyMatch(row -> row.attempt() != null) && rows.size() != 1) throw unavailable();
        return new Item(target, first.state(), rows.stream().map(Row::decision).toList(), first.attempt(), first.binding(),
                rows.size() == 1 ? first.transferSource() : null);
    }

    private static String hex(byte[] bytes) {
        if (bytes == null || bytes.length != 32) throw unavailable();
        return HexFormat.of().formatHex(bytes);
    }

    private static AuthzException unavailable() {
        return new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
    }

    public record Item(PublicationHandoffQueueLedger.Target target, State state, List<Decision> decisions,
                       PublicationHandoffQueueLedger.Attempt attempt,
                       @JsonInclude(JsonInclude.Include.NON_NULL) AttemptBinding binding,
                       @JsonInclude(JsonInclude.Include.NON_NULL) TransferSource transferSource) {
        public Item(PublicationHandoffQueueLedger.Target target, State state, List<Decision> decisions,
                PublicationHandoffQueueLedger.Attempt attempt, AttemptBinding binding) {
            this(target, state, decisions, attempt, binding, null);
        }
    }
    public record AttemptBinding(long planVersion, String snapshotHash, String taskId, String messageId) { }
    private record ImageUse(String uuid, long version, String hash, String right) { }
    public enum ImageMode { SINGLE, GROUP }
    public record Decision(String decisionId, long bindingVersion, long draftRevision, ImageMode mode,
                           String packageId, String packageHash, String contentDigest) { }
    public record TransferSource(long listingId, long listingVersion, String basis) { }
    private record Row(PublicationHandoffQueueLedger.Target target, Decision decision, State state,
                       PublicationHandoffQueueLedger.Attempt attempt, AttemptBinding binding, TransferSource transferSource) { }
}
