package com.bkanent.marketing.campaign;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

/** Marketing-internal LR-223/224 ledger. It neither sends notices nor calls publication providers. */
@Repository
public class PublicationRightsDispositionLedger {
    public static final String ON_SITE = "ON_SITE";
    private static final int HANDOFF_LIMIT = 500;
    private static final Duration GRACE = Duration.ofDays(3);
    private static final String USE_COLUMNS = """
            a.attempt_id,a.receipt_id,a.actor_user_id,a.department_id,a.account_id,a.binding_version,a.platform,
            a.plan_id,a.plan_version,a.snapshot_hash,a.content_id,a.content_revision,a.content_hash,a.external_id,
            a.recorded_at,u.image_uuid,u.image_version,u.image_hash,u.purpose,u.right_id
            """;
    private static final String USE_FROM = """
            FROM marketing_publication_delivery_attempt a
            JOIN marketing_publication_delivery_use u ON u.attempt_id=a.attempt_id
            """;
    private static final String NOT_PUBLISHED = """
            FROM marketing_publication_delivery_correction c
            WHERE c.attempt_id=a.attempt_id AND c.attempt_version=a.attempt_version
              AND c.previous_status=a.status AND c.decision='NOT_PUBLISHED'
            """;
    private static final String USE_BY_IMAGE = "WHERE a.attempt_id=? AND u.image_uuid=? AND a.status='SUCCEEDED'";
    private static final String LOSS_SELECT = "SELECT l.loss_id,l.loss_right_id,l.loss_instant,l.deadline,l.status,"
            + "l.disposition_evidence,l.disposed_at," + USE_COLUMNS + USE_FROM + """
            JOIN marketing_publication_right_loss l ON l.attempt_id=u.attempt_id AND l.image_uuid=u.image_uuid
            """;

    private final JdbcTemplate jdbc;

    public PublicationRightsDispositionLedger(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<ExactUse> findExactUse(String attemptId, String imageUuid) {
        requireUseKey(attemptId, imageUuid);
        return jdbc.query("SELECT " + USE_COLUMNS + USE_FROM + USE_BY_IMAGE
                        + " AND NOT EXISTS (SELECT 1 " + NOT_PUBLISHED + ")",
                (rs, row) -> readUse(rs), attemptId, imageUuid).stream().findFirst();
    }

    /** A caller asserting a loss must supply the complete successful use and its exact loss time. */
    @Transactional
    public Optional<Loss> track(LossEvidence evidence, Instant observedAt) {
        Objects.requireNonNull(evidence);
        Objects.requireNonNull(evidence.use());
        Objects.requireNonNull(evidence.lossInstant());
        return track(evidence.use().attemptId(), evidence.use().imageUuid(), evidence, observedAt);
    }

    /** A delayed revocation cursor is only a hint to read this exact use's full local right history. */
    @Transactional
    public Optional<Loss> trackFromHistory(String attemptId, String imageUuid, Instant observedAt) {
        return track(attemptId, imageUuid, null, observedAt);
    }

    private Optional<Loss> track(String attemptId, String imageUuid, LossEvidence assertion, Instant observedAt) {
        requireWriteTransaction();
        requireUseKey(attemptId, imageUuid);
        Objects.requireNonNull(observedAt);
        return lockUse(attemptId, imageUuid).flatMap(use -> {
            if (assertion != null && !use.equals(assertion.use())) return Optional.empty();
            if (lockCorrection(use.attemptId()).isPresent()) return Optional.empty();
            return lockHistory(use, observedAt).flatMap(history -> history.currentLoss().flatMap(boundary -> {
                if (assertion != null && !boundary.instant().equals(assertion.lossInstant())) return Optional.empty();
                var existing = jdbc.query(LOSS_SELECT + "WHERE l.attempt_id=? AND l.image_uuid=? AND l.loss_instant=? FOR UPDATE",
                        (rs, row) -> readLoss(rs), attemptId, imageUuid, Timestamp.from(boundary.instant()));
                if (!existing.isEmpty()) return Optional.of(existing.get(0));
                String lossId = UUID.randomUUID().toString();
                Instant deadline = boundary.instant().plus(GRACE);
                Status status = ON_SITE.equals(use.platform()) ? Status.PENDING : Status.MANUAL_REQUIRED;
                // The successful attempt lock serializes inserts even before this key exists.
                jdbc.update("""
                        INSERT INTO marketing_publication_right_loss
                            (loss_id,attempt_id,image_uuid,loss_right_id,loss_instant,deadline,status)
                        VALUES (?,?,?,?,?,?,?)
                        """, lossId, attemptId, imageUuid, boundary.rightId(), Timestamp.from(boundary.instant()),
                        Timestamp.from(deadline), status.name());
                return Optional.of(new Loss(lossId, use, boundary.rightId(), boundary.instant(), deadline, status, null, null));
            }));
        });
    }

    /** Retained audit record. Do not expose it without the caller's resource and recipient checks. */
    public Optional<Loss> find(String lossId) {
        requireId(lossId);
        return readLoss(lossId, false);
    }

    /** 调用方已核实原发布人及账户绑定；作用域先于分页。 */
    List<Loss> listPublisherHistory(long actor, long department, long account, long bindingVersion, String platform,
                                    String after, int limit) {
        return listPublisherLosses(actor, department, account, bindingVersion, platform, after, limit, false);
    }

    List<Loss> listPublisherOpenLosses(long actor, long department, long account, long bindingVersion, String platform,
                                       String after, int limit) {
        return listPublisherLosses(actor, department, account, bindingVersion, platform, after, limit, true);
    }

    private List<Loss> listPublisherLosses(long actor, long department, long account, long bindingVersion, String platform,
                                          String after, int limit, boolean openOnly) {
        requirePage(after, limit);
        // 到期不是办结；只按确切已保存的未结状态过滤，不推进现有处置。
        String state = openOnly ? " AND l.status IN ('PENDING','MANUAL_REQUIRED')" : "";
        return jdbc.query(LOSS_SELECT + """
                WHERE a.actor_user_id=? AND a.department_id=? AND a.account_id=? AND a.binding_version=?
                    AND a.platform=? AND a.status='SUCCEEDED' AND l.loss_id>? AND NOT EXISTS (SELECT 1
                """ + NOT_PUBLISHED + ")" + state + " ORDER BY l.loss_id LIMIT ?", (rs, row) -> readLoss(rs),
                actor, department, account, bindingVersion, platform, after, limit);
    }

    /** 只在交接联合快照中复核站内失权，不落新账、不写处置，也不把 MQ 入队当成已展示。 */
    public List<SiteHandoffTarget> readSiteHandoff(long publisher, long department, Instant asOf) {
        if (publisher < 1 || department < 1 || asOf == null) {
            throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        }
        if (!TransactionSynchronizationManager.isActualTransactionActive()
                || !TransactionSynchronizationManager.hasResource(jdbc.getDataSource())
                || !TransactionSynchronizationManager.isCurrentTransactionReadOnly()) throw handoffUnavailable();

        requireFirstSiteLossRecorded(publisher, department, asOf);
        return siteHandoff(publisher, department, asOf, null);
    }

    /** 仅在同一可串行化签收事务中读取一笔确切损失；复用真正的现行授权历史，不作处置。 */
    public List<SiteHandoffTarget> readSiteReceiptLoss(long publisher, long department, String lossId, Instant asOf) {
        if (publisher < 1 || department < 1 || asOf == null || lossId == null) {
            throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        }
        if (!TransactionSynchronizationManager.isActualTransactionActive()
                || !TransactionSynchronizationManager.hasResource(jdbc.getDataSource())
                || !Integer.valueOf(java.sql.Connection.TRANSACTION_SERIALIZABLE)
                        .equals(TransactionSynchronizationManager.getCurrentTransactionIsolationLevel())) throw handoffUnavailable();
        return siteHandoff(publisher, department, asOf, lossId);
    }

    private void requireFirstSiteLossRecorded(long publisher, long department, Instant asOf) {
        // 空失权表不证明没有未结：从已展示的原用图反查首次未落账，按原经办及部门隔离。
        var unrecorded = jdbc.query("SELECT " + USE_COLUMNS + USE_FROM + """
                LEFT JOIN marketing_publication_right r ON r.right_id=u.right_id
                WHERE a.actor_user_id=? AND a.department_id=? AND a.platform='ON_SITE'
                  AND a.status='SUCCEEDED' AND (r.right_id IS NULL OR r.revoked_at<=?)
                  AND NOT EXISTS (SELECT 1 FROM marketing_publication_right_loss l
                    WHERE l.attempt_id=u.attempt_id AND l.image_uuid=u.image_uuid)
                  AND NOT EXISTS (SELECT 1
                """ + NOT_PUBLISHED + ") ORDER BY a.attempt_id,u.image_uuid LIMIT ?",
                (rs, n) -> readUse(rs), publisher, department, Timestamp.from(asOf), HANDOFF_LIMIT + 1);
        if (unrecorded.size() > HANDOFF_LIMIT) throw handoffUnavailable();
        for (var use : unrecorded) {
            requireSiteBinding(new SiteBinding(use.accountId(), use.bindingVersion(), use.departmentId()));
            var history = exactHistory(use, asOf, false).orElseThrow(PublicationRightsDispositionLedger::handoffUnavailable);
            // 精确替代权仍有效不算失权；证明缺失或确有中断则拒绝清单，不伪造处置记录/期限。
            if (history.currentLoss().isPresent()) throw handoffUnavailable();
        }
    }

    private List<SiteHandoffTarget> siteHandoff(long publisher, long department, Instant asOf, String exactLoss) {
        String exact = exactLoss == null ? "" : " AND l.loss_id=? ";
        Object[] args = exactLoss == null ? new Object[] {publisher, department, HANDOFF_LIMIT + 1}
                : new Object[] {publisher, department, exactLoss, 2};
        var candidates = jdbc.query(LOSS_SELECT + """
                WHERE a.actor_user_id=? AND a.department_id=? AND a.platform='ON_SITE'
                  AND a.status='SUCCEEDED' AND l.status='PENDING' AND NOT EXISTS (SELECT 1
                """ + NOT_PUBLISHED + ")" + exact + """
                 ORDER BY a.account_id,a.attempt_id,u.image_uuid,l.loss_instant,l.loss_id LIMIT ?
                """, (rs, row) -> readLoss(rs), args);
        if (candidates.size() > HANDOFF_LIMIT) throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        var byUse = new LinkedHashMap<ExactUse, List<Loss>>();
        candidates.forEach(loss -> byUse.computeIfAbsent(loss.use(), ignored -> new ArrayList<>()).add(loss));
        var verifiedBindings = new HashSet<SiteBinding>();
        var targets = new LinkedHashMap<String, List<SiteHandoffImage>>();
        for (var entry : byUse.entrySet()) {
            var use = entry.getKey();
            var binding = new SiteBinding(use.accountId(), use.bindingVersion(), use.departmentId());
            if (verifiedBindings.add(binding)) requireSiteBinding(binding);
            if (!ON_SITE.equals(use.platform()) || use.externalId() == null || use.externalId().isBlank()) {
                throw handoffUnavailable();
            }
            // 沿用真实处置对具体用权历史的判定；已恢复不能等定时器写回后才离开盘点。
            var boundary = exactHistory(use, asOf, false).orElseThrow(PublicationRightsDispositionLedger::handoffUnavailable)
                    .currentLoss();
            if (boundary.isEmpty()) continue;
            var current = entry.getValue().stream().filter(loss -> loss.lossInstant().equals(boundary.get().instant()))
                    .findFirst().orElseGet(() -> readHandoffEpisode(use, boundary.get().instant()));
            if (!current.status().active() || exactLoss != null && !exactLoss.equals(current.lossId())) continue;
            if (current.status() != Status.PENDING || !current.lossRightId().equals(boundary.get().rightId())
                    || !current.deadline().isAfter(current.lossInstant())) throw handoffUnavailable();
            // 到期不是办结。只保留原截止并标识是否到期，不改展示、不续期。
            targets.computeIfAbsent(use.attemptId(), ignored -> new ArrayList<>()).add(new SiteHandoffImage(
                    current, !asOf.isBefore(current.deadline())));
        }
        return targets.values().stream().map(images -> {
            var use = images.get(0).loss().use();
            return new SiteHandoffTarget(use.attemptId(), use.receiptId(), use.accountId(), use.externalId(),
                    List.copyOf(images));
        }).toList();
    }

    private Loss readHandoffEpisode(ExactUse use, Instant instant) {
        // 后续失权还没落账，不能拿旧期限顶上，也不能把本来源当成没有未结。
        return jdbc.query(LOSS_SELECT + "WHERE l.attempt_id=? AND l.image_uuid=? AND l.loss_instant=?",
                (rs, row) -> readLoss(rs), use.attemptId(), use.imageUuid(), Timestamp.from(instant))
                .stream().findFirst().orElseThrow(PublicationRightsDispositionLedger::handoffUnavailable);
    }

    private void requireSiteBinding(SiteBinding binding) {
        boolean active = jdbc.query("""
                SELECT ca.platform,ca.data_mode,ca.external_account_ref,ch.external_user_id
                FROM marketing_campaign_account ca
                JOIN marketing_department_channel ch ON ch.account_id=ca.id
                WHERE ca.id=? AND ca.active=1 AND ch.active=1 AND ch.department_id=? AND ch.binding_version=?
                """, rs -> rs.next() && ON_SITE.equals(rs.getString("platform")) && "REAL".equals(rs.getString("data_mode"))
                        && rs.getString("external_account_ref") != null && !rs.getString("external_account_ref").isBlank()
                        && rs.getString("external_account_ref").equals(rs.getString("external_user_id")),
                binding.account(), binding.department(), binding.version());
        // 旧渠道绑定不当作空清单，也不沿用过去的绑定授权。
        if (!active) throw handoffUnavailable();
    }

    private static AuthzException handoffUnavailable() {
        return new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
    }

    /** Candidates only: revalidate each immediately before planning a durable notification. Restart each scan at "". */
    public List<Loss> listActiveAfter(String afterLossId, int limit) {
        requirePage(afterLossId, limit);
        return jdbc.query(LOSS_SELECT + """
                WHERE l.status IN ('PENDING','MANUAL_REQUIRED') AND l.loss_id>? ORDER BY l.loss_id LIMIT ?
                """, (rs, row) -> readLoss(rs), afterLossId, limit);
    }

    /** 仅扫描已经生效的站内失权；原账截止保留，不再延缓撤回。 */
    public List<Loss> listDueAfter(String afterLossId, int limit, Instant now) {
        requirePage(afterLossId, limit);
        Objects.requireNonNull(now);
        return jdbc.query(LOSS_SELECT + """
                WHERE l.status='PENDING' AND l.loss_instant<=? AND l.loss_id>? ORDER BY l.loss_id LIMIT ?
                """, (rs, row) -> readLoss(rs), Timestamp.from(now), afterLossId, limit);
    }

    /** Rechecks exact success, original use and continuous loss. May close a stale episode without display changes. */
    @Transactional
    public Optional<Loss> revalidateActive(String lossId, Instant observedAt) {
        return withActive(lossId, observedAt, Optional::of);
    }

    /** 只处理确定已失权的当前站内版本，仍须复核独立授权和展示围栏。 */
    @Transactional
    public Optional<Loss> disposeDue(String lossId, Instant now, OnSiteDisplay display) {
        return withActive(lossId, now, loss -> {
            // Check the immutable target, not a caller-provided classification. No external remove path exists.
            if (!ON_SITE.equals(loss.use().platform()) || display == null) {
                return Optional.of(loss);
            }
            DisplayObservation observed = Objects.requireNonNull(display.inspect(loss.use()));
            return switch (observed.state()) {
                case UNKNOWN -> Optional.of(loss);
                case ALREADY_ABSENT -> Optional.of(close(loss, Status.ALREADY_ABSENT, observed.evidenceRef(), now));
                case COMPLIANT_REPLACEMENT -> Optional.of(close(loss, Status.COMPLIANT_REPLACEMENT, observed.evidenceRef(), now));
                case EXACT_IMAGE, EXACT_INDIVISIBLE_VERSION -> Objects.requireNonNull(display.removeExact(loss.use(), observed))
                        .map(evidence -> close(loss, observed.state() == DisplayState.EXACT_IMAGE
                                ? Status.IMAGE_REMOVED : Status.VERSION_RETAINED_HIDDEN, evidence, now))
                        .or(() -> Optional.of(loss));
            };
        });
    }

    // 只办结站内通知。原投递和实际外部下架状态不写。
    @Transactional
    public Optional<Loss> completeExternalNotice(Loss expected, long recipient, long notificationId,
                                                 String operation, Instant now) {
        if (!isExternalNoticeCandidate(expected) || recipient != expected.use().originalPublisherId()
                || notificationId <= 0 || !List.of("PUBLISH", "MANAGE").contains(operation)) return Optional.empty();
        return withActive(expected.lossId(), now, current -> {
            if (!current.equals(expected)) return Optional.empty();
            var use = current.use();
            // 在同一渠道锁下复查原绑定和原发布人权限，不能用后继人代替。
            boolean allowed = jdbc.query("""
                    SELECT a.external_account_ref,c.external_user_id,a.platform FROM marketing_department_channel_grant g
                    JOIN marketing_department_channel c ON c.account_id=g.account_id AND c.binding_version=g.binding_version
                    JOIN marketing_campaign_account a ON a.id=c.account_id
                    WHERE g.actor_user_id=? AND c.account_id=? AND c.department_id=? AND c.binding_version=?
                      AND a.platform=? AND a.data_mode='REAL' AND a.active=1 AND c.active=1 AND g.active=1
                      AND g.operation=? FOR UPDATE
                    """, rs -> rs.next() && Objects.equals(rs.getString(1), rs.getString(2))
                    && use.platform().equals(rs.getString(3)), recipient, use.accountId(), use.departmentId(),
                    use.bindingVersion(), use.platform(), operation);
            return allowed ? Optional.of(close(current, Status.NOTICE_COMPLETED, "station:" + notificationId, now))
                    : Optional.empty();
        });
    }

    static boolean isExternalNoticeCandidate(Loss loss) {
        if (loss == null || loss.status() != Status.MANUAL_REQUIRED) return false;
        var use = loss.use();
        return "XIAOHONGSHU".equals(use.platform())
                && use.externalId() != null && use.externalId().matches("[A-Za-z0-9_-]{1,128}");
    }

    private Optional<Loss> withActive(String lossId, Instant observedAt, Function<Loss, Optional<Loss>> action) {
        requireWriteTransaction();
        requireId(lossId);
        Objects.requireNonNull(observedAt);
        return readLoss(lossId, false).filter(loss -> loss.status().active()).flatMap(candidate -> {
            var previous = candidate.use();
            var lockedUse = lockUse(previous.attemptId(), previous.imageUuid());
            if (lockedUse.isEmpty() || !lockedUse.get().equals(previous)) return Optional.empty();
            var correction = lockCorrection(previous.attemptId());
            // Do not take the loss lock before rights; dispatch and corrections lock attempt then channel authority.
            var history = correction.isPresent() ? Optional.<History>empty() : lockHistory(previous, observedAt);
            return readLoss(lossId, true).filter(loss -> loss.status().active()).flatMap(loss -> {
                if (observedAt.isBefore(loss.lossInstant())) return Optional.empty();
                if (correction.isPresent()) {
                    close(loss, Status.NOT_PUBLISHED, correction.get(), observedAt);
                    return Optional.empty();
                }
                if (history.isEmpty()) return Optional.empty(); // Missing, inconsistent, or newer evidence: fail closed.
                var verified = history.get();
                if (verified.currentLoss().filter(b -> loss.lossInstant().equals(b.instant())).isPresent()) {
                    return action.apply(loss);
                }
                verified.restorationAfter(loss.lossInstant())
                        .ifPresent(right -> close(loss, Status.COVERAGE_RESTORED, right.id(), observedAt));
                return Optional.empty();
            });
        });
    }

    private Optional<ExactUse> lockUse(String attemptId, String imageUuid) {
        // Take the attempt lock before the image join, regardless of the optimizer's join order.
        boolean succeeded = jdbc.query("""
                SELECT status FROM marketing_publication_delivery_attempt WHERE attempt_id=? FOR UPDATE
                """, rs -> rs.next() && "SUCCEEDED".equals(rs.getString(1)), attemptId);
        if (!succeeded) return Optional.empty();
        return jdbc.query("SELECT " + USE_COLUMNS + USE_FROM + USE_BY_IMAGE + " FOR UPDATE",
                (rs, row) -> readUse(rs), attemptId, imageUuid).stream().findFirst();
    }

    private Optional<String> lockCorrection(String attemptId) {
        return jdbc.query("""
                SELECT c.correction_id FROM marketing_publication_delivery_correction c
                JOIN marketing_publication_delivery_attempt a ON a.attempt_id=c.attempt_id
                  AND a.attempt_version=c.attempt_version AND a.status=c.previous_status
                WHERE a.attempt_id=? AND c.decision='NOT_PUBLISHED' FOR UPDATE
                """, (rs, row) -> rs.getString(1), attemptId).stream().findFirst();
    }

    private Optional<History> lockHistory(ExactUse use, Instant observedAt) {
        // Same account -> channel order as DepartmentPublicationAuthority. Holding the channel lock also fences
        // insertion of an independent right; locking only current rights would leave that race open.
        var platforms = jdbc.query("SELECT platform FROM marketing_campaign_account WHERE id=? FOR UPDATE",
                (rs, row) -> rs.getString(1), use.accountId());
        if (!platforms.equals(List.of(use.platform()))) return Optional.empty();
        if (jdbc.query("SELECT account_id FROM marketing_department_channel WHERE account_id=? FOR UPDATE",
                (rs, row) -> rs.getLong(1), use.accountId()).isEmpty()) return Optional.empty();
        return exactHistory(use, observedAt, true);
    }

    private Optional<History> exactHistory(ExactUse use, Instant observedAt, boolean lock) {
        var matching = jdbc.query("""
                SELECT right_id,content_id,content_hash,image_uuid,image_hash,purpose,approved_at,revoked_at
                FROM marketing_publication_right
                WHERE account_id=? AND binding_version=? AND content_id=? AND content_revision=? AND content_hash=?
                  AND image_uuid=? AND image_version=? AND image_hash=? AND purpose=?
                """ + (lock ? " FOR UPDATE" : " LIMIT " + (HANDOFF_LIMIT + 1)), (rs, row) -> {
            // SQL can use the installed index/collation, but only byte-exact scope is evidence (legacy collation may fold case).
            if (!use.contentId().equals(rs.getString("content_id")) || !use.contentHash().equals(rs.getString("content_hash"))
                    || !use.imageUuid().equals(rs.getString("image_uuid")) || !use.imageHash().equals(rs.getString("image_hash"))
                    || !use.purpose().equals(rs.getString("purpose"))) return null;
            return new RightInterval(rs.getString("right_id"), instant(rs, "approved_at"), instant(rs, "revoked_at"));
        }, use.accountId(), use.bindingVersion(), use.contentId(), use.contentRevision(), use.contentHash(),
                use.imageUuid(), use.imageVersion(), use.imageHash(), use.purpose());
        if (!lock && matching.size() > HANDOFF_LIMIT) throw handoffUnavailable();
        matching = matching.stream().filter(Objects::nonNull).toList();
        if (observedAt.isBefore(use.publishedAt()) || matching.stream().anyMatch(right -> !right.coherentAt(observedAt))) {
            return Optional.empty();
        }
        // A terminal receipt is our durable lower boundary for a proven publication. Do not infer losses before it.
        // Treat a revocation in the same stored microsecond as the receipt as a possible immediate loss.
        if (matching.stream().noneMatch(right -> right.id().equals(use.originalRightId()) && right.nonEmpty()
                && !right.start().isAfter(use.publishedAt()) && (right.end() == null || !right.end().isBefore(use.publishedAt())))) {
            return Optional.empty();
        }
        return Optional.of(new History(matching.stream().filter(RightInterval::nonEmpty).toList()));
    }

    private Optional<Loss> readLoss(String lossId, boolean lock) {
        return jdbc.query(LOSS_SELECT + "WHERE l.loss_id=?" + (lock ? " FOR UPDATE" : ""),
                (rs, row) -> readLoss(rs), lossId).stream().findFirst();
    }

    private Loss close(Loss loss, Status state, String evidence, Instant now) {
        requireReference(evidence);
        if (jdbc.update("""
                UPDATE marketing_publication_right_loss SET status=?,disposition_evidence=?,disposed_at=?
                WHERE loss_id=? AND status=?
                """, state.name(), evidence, Timestamp.from(now), loss.lossId(), loss.status().name()) != 1) {
            throw new IllegalStateException("publication loss changed while locked");
        }
        // Read back the database's microsecond representation, including when the worker clock has finer precision.
        return readLoss(loss.lossId(), true).orElseThrow();
    }

    private static Loss readLoss(ResultSet rs) throws SQLException {
        return new Loss(rs.getString("loss_id"), readUse(rs), rs.getString("loss_right_id"), instant(rs, "loss_instant"),
                instant(rs, "deadline"), Status.valueOf(rs.getString("status")), rs.getString("disposition_evidence"),
                instant(rs, "disposed_at"));
    }

    private static ExactUse readUse(ResultSet rs) throws SQLException {
        return new ExactUse(rs.getString("attempt_id"), rs.getString("receipt_id"), rs.getLong("actor_user_id"),
                rs.getLong("department_id"), rs.getLong("account_id"), rs.getLong("binding_version"), rs.getString("platform"),
                rs.getString("plan_id"), rs.getLong("plan_version"), rs.getString("snapshot_hash"), rs.getString("content_id"),
                rs.getLong("content_revision"), rs.getString("content_hash"), rs.getString("image_uuid"),
                rs.getLong("image_version"), rs.getString("image_hash"), rs.getString("purpose"), rs.getString("right_id"),
                rs.getString("external_id"), instant(rs, "recorded_at"));
    }

    private static Instant instant(ResultSet rs, String name) throws SQLException {
        var value = rs.getTimestamp(name);
        return value == null ? null : value.toInstant();
    }

    private void requireWriteTransaction() {
        if (!TransactionSynchronizationManager.isActualTransactionActive()
                || !TransactionSynchronizationManager.hasResource(jdbc.getDataSource())
                || TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
            throw new IllegalTransactionStateException("publication disposition requires a Marketing JDBC write transaction");
        }
    }

    private static void requireUseKey(String attemptId, String imageUuid) {
        requireId(attemptId);
        requireId(imageUuid);
    }

    private static void requirePage(String afterLossId, int limit) {
        Objects.requireNonNull(afterLossId);
        if (!afterLossId.isEmpty()) requireId(afterLossId);
        if (limit < 1 || limit > 100) throw new IllegalArgumentException("invalid publication loss page size");
    }

    private static void requireId(String value) {
        if (value == null || !value.matches("[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}")) {
            throw new IllegalArgumentException("a canonical UUID is required");
        }
    }

    private static void requireReference(String value) {
        if (value == null || !value.matches("[\\x21-\\x7e]{1,128}")) {
            throw new IllegalArgumentException("a bounded disposition evidence reference is required");
        }
    }

    public record ExactUse(String attemptId, String receiptId, long originalPublisherId, long departmentId, long accountId,
                           long bindingVersion, String platform, String planId, long planVersion, String snapshotHash,
                           String contentId, long contentRevision, String contentHash, String imageUuid, long imageVersion,
                           String imageHash, String purpose, String originalRightId, String externalId, Instant publishedAt) { }

    private record SiteBinding(long account, long version, long department) { }

    public record SiteHandoffTarget(String attemptId, String receiptId, long accountId, String targetId,
                                    List<SiteHandoffImage> affectedImages) { }

    public record SiteHandoffImage(Loss loss, boolean due) { }

    public record LossEvidence(ExactUse use, Instant lossInstant) { }

    public record Loss(String lossId, ExactUse use, String lossRightId, Instant lossInstant, Instant deadline, Status status,
                       String dispositionEvidence, Instant disposedAt) { }

    public enum Status {
        PENDING, MANUAL_REQUIRED, COVERAGE_RESTORED, NOT_PUBLISHED, ALREADY_ABSENT, COMPLIANT_REPLACEMENT,
        IMAGE_REMOVED, VERSION_RETAINED_HIDDEN, NOTICE_COMPLETED;

        private boolean active() {
            return this == PENDING || this == MANUAL_REQUIRED;
        }
    }

    public enum DisplayState { EXACT_IMAGE, EXACT_INDIVISIBLE_VERSION, ALREADY_ABSENT, COMPLIANT_REPLACEMENT, UNKNOWN }

    public record DisplayObservation(DisplayState state, String revisionFence, String evidenceRef) {
        public DisplayObservation {
            Objects.requireNonNull(state);
            switch (state) {
                case EXACT_IMAGE, EXACT_INDIVISIBLE_VERSION -> requireReference(revisionFence);
                case ALREADY_ABSENT, COMPLIANT_REPLACEMENT -> requireReference(evidenceRef);
                case UNKNOWN -> { }
            }
        }
    }

    /** Trusted Marketing-local operations only, using the very same JDBC transaction. */
    public interface OnSiteDisplay {
        /** Read the current target under a lock or with a revision fence. Unknown is never proof of absence or replacement. */
        DisplayObservation inspect(ExactUse use);

        /** CAS the observed fence and exact use; hide only that image, or retain and hide the exact indivisible version.
         *  Returns durable evidence only after a successful write. Empty means no state change, including a lost fence. */
        Optional<String> removeExact(ExactUse use, DisplayObservation observed);
    }

    private record RightInterval(String id, Instant start, Instant end) {
        boolean coherentAt(Instant observedAt) {
            return start != null && !start.isAfter(observedAt)
                    && (end == null || (!end.isAfter(observedAt) && !end.isBefore(start)));
        }

        boolean nonEmpty() {
            return end == null || end.isAfter(start);
        }
    }

    private record Boundary(String rightId, Instant instant) { }

    private record History(List<RightInterval> rights) {
        Optional<Boundary> currentLoss() {
            // With a verified original interval covering publication, the latest positive interval's latest end
            // is the start of the current uninterrupted gap. Any open interval means coverage never ended (or resumed).
            if (rights.stream().anyMatch(right -> right.end() == null)) return Optional.empty();
            return rights.stream().max(Comparator.comparing(RightInterval::end).thenComparing(RightInterval::id))
                    .map(right -> new Boundary(right.id(), right.end()));
        }

        Optional<RightInterval> restorationAfter(Instant lossInstant) {
            return rights.stream().filter(right -> !right.start().isBefore(lossInstant))
                    .min(Comparator.comparing(RightInterval::start).thenComparing(RightInterval::id));
        }
    }
}
