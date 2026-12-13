package com.bkanent.marketing.draft;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.marketing.draft.TradeMarketingDraftService.SaleOrigin;
import com.fasterxml.jackson.annotation.JsonInclude;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;

@Service
public class TradeMarketingDraftRecoveryService {
    private static final String BASE = "/marketing/drafts/v2/trade";
    private final JdbcTemplate jdbc;

    public TradeMarketingDraftRecoveryService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public PendingInventoryPage pendingInventory(String after, int limit) {
        long actor = requireInventoryActor();
        if (limit < 1 || limit > 50
                || after != null && !after.matches("mt[pr]-[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")) {
            throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        }
        try {
            // 同一条语句复用两类待审条件；翻页只看稳定回执号，不因之前的任务关闭而跳过下一条。
            var rows = jdbc.query("""
                    SELECT work_ref,draft_id,revision,work_kind FROM (
                      SELECT r.review_id AS work_ref,r.draft_id,r.revision,'TRADE_DRAFT_TEXT_REVIEW' AS work_kind
                    """ + TradeMarketingDraftService.PENDING_TEXT + """
                      UNION ALL
                      SELECT p.packet_id AS work_ref,p.draft_id,p.revision,'TRADE_IMAGE_PACKET' AS work_kind
                    """ + TradeMarketingImageFindingService.PENDING_IMAGE + """
                    ) work
                    WHERE work_ref>?
                    ORDER BY work_ref
                    LIMIT ?
                    """, (row, n) -> {
                        String kind = row.getString(4);
                        return new PendingInventoryItem(row.getString(1), row.getString(2), row.getLong(3), kind,
                                "TRADE_IMAGE_PACKET".equals(kind) ? "PENDING_DEIDENTIFICATION_REVIEW" : "PENDING_REVIEW");
                    }, actor, actor, after == null ? "" : after, limit + 1);
            if (requireInventoryActor() != actor) throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
            boolean hasMore = rows.size() > limit;
            // 盘点不证明房源仍可办理，也不授予接手；打开或决定仍要走原有领域权限和房源复查。
            return new PendingInventoryPage(List.copyOf(rows.subList(0, Math.min(limit, rows.size()))),
                    hasMore ? rows.get(limit - 1).workRef() : null, hasMore);
        } catch (DataAccessException unavailable) {
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
    }

    public OpenDraftInventory openDraftInventory(String after, int limit) {
        long actor = requireInventoryActor();
        if (limit < 1 || limit > 50 || after != null && !after.matches("mtd-[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")) {
            throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        }
        try {
            // 只按稿头盘点，每稿一行。旧审核和旧退回保留历史，不成为新修订的待办。
            var rows = jdbc.query(openDraftSql(false, false, false),
                    (row, n) -> new OpenDraftItem(row.getString(1), row.getLong(2), "TRADE_MARKETING_DRAFT",
                            row.getString(3)), actor, actor, after == null ? "" : after, limit + 1);
            if (requireInventoryActor() != actor) throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
            // 版本不一致仍保留待核对项。盘点不判定放行资格，不接替逐条查房或审批。
            boolean hasMore = rows.size() > limit;
            return new OpenDraftInventory("OWNED_TRADE_DRAFTS_CURRENT_VIEW",
                    List.copyOf(rows.subList(0, Math.min(limit, rows.size()))),
                    hasMore ? rows.get(limit - 1).draftId() : null, hasMore);
        } catch (DataAccessException unavailable) {
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
    }

    private static String openDraftSql(boolean handoff, boolean exact, boolean originalScope) {
        String evidenceFields = handoff ? """
                CASE WHEN current_group.submission_id IS NOT NULL AND gd.submission_id IS NULL
                          AND gc.submission_id IS NULL THEN 'TRADE_IMAGE_GROUP'
                     WHEN r.review_id IS NOT NULL THEN 'TRADE_DRAFT_TEXT_REVIEW'
                     WHEN p.packet_id IS NOT NULL THEN 'TRADE_IMAGE_PACKET' END AS receipt_kind,
                COALESCE(current_group.submission_id,r.review_id,p.packet_id) AS receipt_ref,
                COALESCE(current_group.group_hash,r.content_digest,p.preview_hash) AS receipt_digest,
                """ : "NULL AS receipt_kind,NULL AS receipt_ref,NULL AS receipt_digest, ";
        String groupState = handoff ? """
                WHEN v.revision IS NULL THEN 'MISSING_HEAD'
                WHEN g.submission_id IS NOT NULL AND (r.review_id IS NOT NULL OR p.packet_id IS NOT NULL
                     OR current_group.submission_id IS NULL OR gd.actor_user_id<>d.actor_user_id
                     OR gc.actor_user_id<>d.actor_user_id) THEN 'SOURCE_RECHECK_REQUIRED'
                WHEN gd.decision_kind='RETURN' AND gc.submission_id IS NULL THEN 'CHANGES_REQUESTED'
                WHEN gd.decision_kind='CONFIRM' AND gc.confirmation_id=gd.decision_id
                     AND gc.group_hash=g.group_hash AND gc.content_digest=v.content_digest
                     AND gc.draft_id=d.draft_id AND gc.revision=v.revision AND gc.group_id=g.group_id
                     THEN 'INTERNALLY_CLOSED'
                WHEN g.submission_id IS NOT NULL AND (gd.submission_id IS NOT NULL OR gc.submission_id IS NOT NULL)
                     THEN 'SOURCE_RECHECK_REQUIRED'
                WHEN g.submission_id IS NOT NULL THEN 'PENDING_REVIEW'
                """ : "";
        String groupJoin = handoff ? """
                LEFT JOIN marketing_trade_image_group_submission g ON g.draft_id=d.draft_id
                    AND g.actor_user_id=d.actor_user_id AND g.revision=v.revision
                LEFT JOIN marketing_trade_image_group_decision gd ON gd.submission_id=g.submission_id
                LEFT JOIN marketing_trade_image_group_confirmation gc ON gc.submission_id=g.submission_id
                LEFT JOIN (
                    SELECT s.submission_id,s.group_hash
                """ + TradeMarketingImageGroupSubmissionLedger.CURRENT_EVIDENCE + """
                ) current_group ON current_group.submission_id=g.submission_id
                """ : "";
        // 只查有确切原组织的当前稿；新版、历史缺证和别的部门在分页前排除。
        String scoped = originalScope ? """
                AND EXISTS (SELECT 1 FROM marketing_trade_draft_original_scope o
                    WHERE o.draft_id=v.draft_id AND o.revision=v.revision AND o.actor_user_id=v.actor_user_id
                      AND o.content_digest=v.content_digest AND o.company_id=? AND o.department_id=?)
                """ : "";
        String stateFilter = originalScope ? "draft_state IN ('UNSUBMITTED','CHANGES_REQUESTED')"
                : "draft_state<>'INTERNALLY_CLOSED'";
        String headJoin = handoff ? "LEFT JOIN" : "JOIN";
        return """
            SELECT draft_id,revision,draft_state,content_digest,receipt_kind,receipt_ref,receipt_digest FROM (
              SELECT d.draft_id,v.revision,v.content_digest,
                """ + evidenceFields + """
                CASE
                  """ + groupState + """
                  WHEN r.review_id IS NULL AND p.packet_id IS NULL THEN 'UNSUBMITTED'
                  WHEN r.review_id IS NOT NULL AND p.packet_id IS NOT NULL THEN 'SOURCE_RECHECK_REQUIRED'
                  WHEN r.review_id IS NOT NULL AND (r.content_digest<>v.content_digest
                      OR r.source_system<>v.source_system OR r.source_id<>v.source_id
                      OR r.marketing_use<>v.marketing_use OR r.listing_version<>v.listing_version
                      OR r.basis_ref<>v.basis_ref) THEN 'SOURCE_RECHECK_REQUIRED'
                  WHEN p.packet_id IS NOT NULL AND (current_image.packet_id IS NULL OR
                      (f.finding_id IS NOT NULL AND cf.confirmation_id IS NOT NULL) OR (cf.confirmation_id IS NOT NULL
                        AND cf.preview_hash<>p.preview_hash))
                      THEN 'SOURCE_RECHECK_REQUIRED'
                  WHEN f.finding_id IS NOT NULL OR x.outcome='REQUEST_CHANGES' THEN 'CHANGES_REQUESTED'
                  WHEN cf.confirmation_id IS NOT NULL OR x.outcome='APPROVE_INTERNAL' THEN 'INTERNALLY_CLOSED'
                  ELSE 'PENDING_REVIEW'
                END AS draft_state
              FROM marketing_trade_draft d
              """ + headJoin + """
               marketing_trade_draft_revision v ON v.draft_id=d.draft_id AND v.actor_user_id=d.actor_user_id
                                                    AND v.revision=d.current_revision
              LEFT JOIN marketing_trade_draft_review r ON r.draft_id=d.draft_id AND r.actor_user_id=d.actor_user_id
                                                       AND r.revision=v.revision
              LEFT JOIN marketing_trade_draft_decision x ON x.review_id=r.review_id AND x.actor_user_id=d.actor_user_id
              LEFT JOIN marketing_trade_image_review_packet p ON p.draft_id=d.draft_id AND p.actor_user_id=d.actor_user_id
                                                              AND p.revision=v.revision
              LEFT JOIN marketing_trade_image_finding f ON f.packet_id=p.packet_id AND f.actor_user_id=d.actor_user_id
              LEFT JOIN marketing_trade_image_internal_confirmation cf ON cf.packet_id=p.packet_id
                    AND cf.actor_user_id=d.actor_user_id
              LEFT JOIN (
                SELECT p.packet_id
            """ + TradeMarketingImageFindingService.CURRENT_IMAGE + """
              ) current_image ON current_image.packet_id=p.packet_id
              """ + groupJoin + """
              WHERE d.actor_user_id=? AND d.draft_id
            """ + (exact ? "=?" : ">?") + " " + scoped + """
            ) draft_inventory
            WHERE
            """ + stateFilter + " " + """
            ORDER BY draft_id
            LIMIT ?
            """;
    }

    // 由交接层验证当前指派和在岗；只取稿头及真实待审引用，不拼两个本人接口的分页。
    public static List<HandoffDraft> readHandoffDrafts(JdbcTemplate jdbc, long owner, int bound) {
        if (owner < 1 || bound < 1 || bound > 500) throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        return readHandoffDraftRows(jdbc, owner, "", bound, false);
    }

    public static List<HandoffDraft> readScopedUnsubmittedOrReturned(JdbcTemplate jdbc, long owner,
            long company, long department, int bound) {
        if (owner < 1 || company < 1 || department < 1 || bound < 1 || bound > 500) {
            throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        }
        return readHandoffRows(jdbc, openDraftSql(true, false, true), bound,
                owner, owner, owner, "", company, department, bound + 1);
    }

    public static java.util.Optional<HandoffDraft> readScopedDraftForReceipt(JdbcTemplate jdbc, long owner,
            long company, long department, String draft) {
        return readHandoffRows(jdbc, openDraftSql(true, true, true), 1,
                owner, owner, owner, draft, company, department, 2).stream().findFirst();
    }

    // 升级前的历史签收仍可读；缺新证据表只禁止新切片，不认作来源已验证。
    public static boolean scopedReceiptSourceInstalled(JdbcTemplate jdbc) {
        return Boolean.TRUE.equals(jdbc.execute((org.springframework.jdbc.core.ConnectionCallback<Boolean>) connection -> {
            var meta = connection.getMetaData();
            String expected = "marketing_trade_draft_original_scope";
            String pattern = meta.storesUpperCaseIdentifiers() ? expected.toUpperCase(java.util.Locale.ROOT) : expected;
            try (var tables = meta.getTables(connection.getCatalog(), connection.getSchema(), pattern, null)) {
                while (tables.next()) if (expected.equalsIgnoreCase(tables.getString("TABLE_NAME"))) return true;
                return false;
            }
        }));
    }

    /** 确切签收只复核同版正待审稿，不扫其他人的稿件或读取正文。 */
    public static java.util.Optional<HandoffDraft> readPendingReceiptDraft(JdbcTemplate jdbc, long owner, String draft) {
        return readHandoffDraftRows(jdbc, owner, draft, 1, true).stream().findFirst()
                .filter(row -> row.pending() != null && "PENDING_REVIEW".equals(row.state()));
    }

    private static List<HandoffDraft> readHandoffDraftRows(JdbcTemplate jdbc, long owner, String reference, int bound,
            boolean exact) {
        return readHandoffRows(jdbc, openDraftSql(true, exact, false), bound, owner, owner, owner, reference, bound + 1);
    }

    private static List<HandoffDraft> readHandoffRows(JdbcTemplate jdbc, String sql, int bound, Object... args) {
        var rows = jdbc.query(sql, (row, n) -> {
            var state = row.getString("draft_state");
            if ("MISSING_HEAD".equals(state)) throw unavailableHandoffSource();
            var pending = "PENDING_REVIEW".equals(state)
                    ? new HandoffReview(row.getString("receipt_kind"), row.getString("receipt_ref"),
                            row.getLong("revision"), HexFormat.of().formatHex(row.getBytes("receipt_digest")))
                    : null;
            return new HandoffDraft(row.getString("draft_id"), row.getLong("revision"),
                    HexFormat.of().formatHex(row.getBytes("content_digest")), state, pending);
        }, args);
        if (rows.size() > bound) throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        String previous = "";
        for (var row : rows) {
            if (row.draftId().compareTo(previous) <= 0) throw unavailableHandoffSource();
            previous = row.draftId();
        }
        return List.copyOf(rows);
    }

    private static AuthzException unavailableHandoffSource() {
        return new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
    }

    public record HandoffDraft(String draftId, long revision, String contentDigest, String state, HandoffReview pending) { }
    public record HandoffReview(String kind, String ref, long revision, String evidenceDigest) { }

    public record OpenDraftItem(String draftId, long revision, String kind, String state) { }

    public record OpenDraftInventory(String scope, List<OpenDraftItem> items,
            @JsonInclude(JsonInclude.Include.NON_NULL) String nextAfter, boolean hasMore) { }

    private static long requireInventoryActor() {
        AuthzRequestScope.requireOperation(MarketingDraftWorkflowHandler.REVIEW);
        return TradeMarketingDraftService.actor();
    }

    public record PendingInventoryItem(String workRef, String draftId, long revision, String kind, String state) { }
    public record PendingInventoryPage(List<PendingInventoryItem> items,
            @JsonInclude(JsonInclude.Include.NON_NULL) String nextAfter, boolean hasMore) { }

    public ConversionPage read(SaleOrigin origin, int page, int pageSize) {
        long actor = TradeMarketingDraftService.actor();
        return readScoped(origin, page, pageSize, actor, AuthzRequestScope.hasOperation(MarketingDraftWorkflowHandler.REVIEW),
                false, false, () -> TradeMarketingDraftService.ensureActor(actor));
    }

    ConversionPage readForWorkflow(SaleOrigin origin, int page, int pageSize, long actor, boolean includePending,
                                   boolean includeGroup, Runnable reauthorize) {
        return readScoped(origin, page, pageSize, actor, false, includePending, includeGroup, reauthorize);
    }

    private ConversionPage readScoped(SaleOrigin origin, int page, int pageSize, long actor, boolean reviewer,
                                      boolean includePending, boolean includeGroup, Runnable reauthorize) {
        reauthorize.run();
        if (!TradeMarketingDraftService.validSaleOrigin(origin) || page < 1 || page > 500 || pageSize < 1 || pageSize > 50) {
            throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        }
        try {
            var owned = jdbc.query("""
                    SELECT d.current_revision, v.content_hash
                    FROM marketing_workflow_draft d LEFT JOIN marketing_workflow_draft_revision v
                      ON v.content_id=d.content_id AND v.revision_no=?
                    WHERE d.content_id=? AND d.owner_user_id=?
                    """, (row, n) -> new Source(row.getLong(1), row.getString(2)), origin.revision(), origin.contentId(), actor);
            if (owned.size() != 1) throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
            var source = owned.get(0);
            if (!origin.contentHash().equals(source.hash()) || origin.revision() > source.current()) {
                throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
            }
            // 复用待审队列的同一条件，在同一快照中关联当前有效图版；不读取 PNG 或逐条跨域请求。
            String imageProjection = includePending ? ", pending_image.packet_id " : "";
            String exactText = includePending ? " AND r.content_digest=v.content_digest " : "";
            String imageJoin = includePending ? """
                    LEFT JOIN (
                        SELECT p.packet_id,p.draft_id,p.revision,p.actor_user_id
                    """ + TradeMarketingImageFindingService.PENDING_IMAGE + """
                    ) pending_image ON pending_image.draft_id=d.draft_id AND pending_image.revision=v.revision
                                   AND pending_image.actor_user_id=d.actor_user_id
                    """ : "";
            String groupProjection = includeGroup ? ", pending_group.submission_id, pending_group.group_id, pending_group.group_hash " : "";
            String groupJoin = includeGroup ? """
                    LEFT JOIN (
                        SELECT s.submission_id,s.group_id,s.group_hash,s.draft_id,s.revision,s.actor_user_id
                    """ + TradeMarketingImageGroupSubmissionLedger.CURRENT_PENDING + """
                    ) pending_group ON pending_group.draft_id=d.draft_id AND pending_group.revision=v.revision
                                   AND pending_group.actor_user_id=d.actor_user_id
                    """ : "";
            var arguments = new java.util.ArrayList<>();
            if (includePending) arguments.add(actor);
            if (includeGroup) arguments.add(actor);
            arguments.addAll(List.of(actor, origin.contentId(), origin.revision(), origin.contentHash(), pageSize + 1,
                    (long) (page - 1) * pageSize));
            var rows = jdbc.query("""
                    SELECT d.draft_id,v.revision,v.marketing_use,v.content_digest,v.saved_ms,r.review_id,x.outcome,
                           prev.revision AS previous_revision,previous_decision.outcome AS previous_outcome
                    """ + imageProjection + groupProjection + """
                    FROM marketing_trade_draft_sale_origin o
                    JOIN marketing_workflow_draft legacy ON legacy.content_id=o.legacy_content_id AND legacy.owner_user_id=o.actor_user_id
                    JOIN marketing_trade_draft d ON d.draft_id=o.draft_id AND d.actor_user_id=o.actor_user_id
                    JOIN marketing_trade_draft_revision v ON v.draft_id=d.draft_id AND v.revision=d.current_revision AND v.actor_user_id=d.actor_user_id
                    LEFT JOIN marketing_trade_draft_review r ON r.draft_id=d.draft_id AND r.revision=v.revision AND r.actor_user_id=d.actor_user_id
                    """ + exactText + """
                    LEFT JOIN marketing_trade_draft_decision x ON x.review_id=r.review_id AND x.actor_user_id=d.actor_user_id
                    LEFT JOIN marketing_trade_draft_review prev ON prev.draft_id=d.draft_id
                      AND prev.actor_user_id=d.actor_user_id AND prev.revision=(
                        SELECT MAX(older.revision) FROM marketing_trade_draft_review older
                        WHERE older.draft_id=d.draft_id AND older.actor_user_id=d.actor_user_id AND older.revision<v.revision
                      )
                    LEFT JOIN marketing_trade_draft_decision previous_decision
                      ON previous_decision.review_id=prev.review_id AND previous_decision.actor_user_id=d.actor_user_id
                    """ + imageJoin + groupJoin + """
                    WHERE o.actor_user_id=? AND o.legacy_content_id=? AND o.legacy_revision=? AND o.legacy_hash=?
                    ORDER BY d.draft_id
                    LIMIT ? OFFSET ?
                    """, (row, n) -> row(row, reviewer, includePending, includeGroup), arguments.toArray());
            reauthorize.run();
            return new ConversionPage(origin.contentId(), origin.revision(), origin.revision() == source.current(),
                    rows.stream().limit(pageSize).toList(), page, pageSize, page < 500 && rows.size() > pageSize);
        } catch (DataAccessException unavailable) {
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
    }

    private static Conversion row(ResultSet row, boolean reviewer, boolean includePending, boolean includeGroup) throws SQLException {
        String draftId = row.getString(1);
        long revision = row.getLong(2);
        String draftPath = BASE + "/" + draftId;
        String revisionPath = draftPath + "/revisions/" + revision;
        String reviewId = row.getString(6);
        String decision = row.getString(7);
        String currentStatus = decision != null ? decision : reviewId == null ? "DRAFT" : "PENDING_REVIEW";
        String nextAction = switch (currentStatus) {
            case "DRAFT" -> "SUBMIT_REVIEW";
            case "PENDING_REVIEW" -> reviewer ? "DECIDE_REVIEW" : "VIEW_REVIEW";
            case "REQUEST_CHANGES" -> "REVISE_DRAFT";
            case "APPROVE_INTERNAL" -> "VIEW_DECISION";
            default -> throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        };
        String actionPath = switch (nextAction) {
            case "SUBMIT_REVIEW" -> draftPath + "/reviews";
            case "DECIDE_REVIEW" -> draftPath + "/reviews/decision";
            case "VIEW_REVIEW" -> revisionPath + "/review";
            case "REVISE_DRAFT" -> BASE;
            default -> revisionPath + "/review/decision";
        };
        var previousRevision = row.getObject(8, Long.class);
        String previousDecision = row.getString(9);
        String previousPath = previousRevision == null ? null : draftPath + "/revisions/" + previousRevision + "/review";
        var history = previousPath == null ? null : new PreviousReview(previousRevision,
                previousDecision == null ? "SUBMITTED" : previousDecision, previousPath,
                previousDecision == null ? null : previousPath + "/decision");
        var group = !includeGroup || row.getString("submission_id") == null ? null
                : new PendingGroup(row.getString("submission_id"), row.getString("group_id"),
                        HexFormat.of().formatHex(row.getBytes("group_hash")));
        return new Conversion("TRADE_DRAFT_FROM_SALE", draftId, revision, row.getString(3),
                HexFormat.of().formatHex(row.getBytes(4)), Instant.ofEpochMilli(row.getLong(5)), revisionPath, currentStatus,
                nextAction, actionPath, reviewId, reviewId == null ? null : revisionPath + "/review", history,
                includePending ? row.getString(10) : null, group, false);
    }

    public record ConversionPage(String contentId, long sourceRevision, boolean sourceCurrent, List<Conversion> items,
                                 int page, int pageSize, boolean hasMore) { }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Conversion(String kind, String draftId, long revision, String marketingUse, String contentDigest,
                             Instant savedAt, String draftPath, String status, String nextAction, String actionPath,
                             String reviewId, String reviewPath, PreviousReview previousReview, String pendingImagePacketId,
                             PendingGroup pendingImageGroup, boolean publishable) { }

    public record PendingGroup(String submissionId, String groupId, String groupHash) { }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record PreviousReview(long revision, String status, String reviewPath, String decisionReceiptPath) { }

    private record Source(long current, String hash) { }
}
