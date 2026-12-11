package com.bkanent.marketing.campaign;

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
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

/** Marketing-internal LR-223/224 ledger. It neither sends notices nor calls publication providers. */
@Repository
public class PublicationRightsDispositionLedger {
    public static final String ON_SITE = "ON_SITE";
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

    /** Candidates only: revalidate each immediately before planning a durable notification. Restart each scan at "". */
    public List<Loss> listActiveAfter(String afterLossId, int limit) {
        requirePage(afterLossId, limit);
        return jdbc.query(LOSS_SELECT + """
                WHERE l.status IN ('PENDING','MANUAL_REQUIRED') AND l.loss_id>? ORDER BY l.loss_id LIMIT ?
                """, (rs, row) -> readLoss(rs), afterLossId, limit);
    }

    /** Only on-site rows need an automatic due pass; external rows start and remain manual while uncovered. */
    public List<Loss> listDueAfter(String afterLossId, int limit, Instant now) {
        requirePage(afterLossId, limit);
        Objects.requireNonNull(now);
        return jdbc.query(LOSS_SELECT + """
                WHERE l.status='PENDING' AND l.deadline<=? AND l.loss_id>? ORDER BY l.loss_id LIMIT ?
                """, (rs, row) -> readLoss(rs), Timestamp.from(now), afterLossId, limit);
    }

    /** Rechecks exact success, original use and continuous loss. May close a stale episode without display changes. */
    @Transactional
    public Optional<Loss> revalidateActive(String lossId, Instant observedAt) {
        return withActive(lossId, observedAt, Optional::of);
    }

    /** Never touch any display before its deadline or without current exact coverage and display checks. */
    @Transactional
    public Optional<Loss> disposeDue(String lossId, Instant now, OnSiteDisplay display) {
        return withActive(lossId, now, loss -> {
            // Check the immutable target, not a caller-provided classification. No external remove path exists.
            if (!ON_SITE.equals(loss.use().platform()) || now.isBefore(loss.deadline()) || display == null) {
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
        var matching = jdbc.query("""
                SELECT right_id,content_id,content_hash,image_uuid,image_hash,purpose,approved_at,revoked_at
                FROM marketing_publication_right
                WHERE account_id=? AND binding_version=? AND content_id=? AND content_revision=? AND content_hash=?
                  AND image_uuid=? AND image_version=? AND image_hash=? AND purpose=? FOR UPDATE
                """, (rs, row) -> {
            // SQL can use the installed index/collation, but only byte-exact scope is evidence (legacy collation may fold case).
            if (!use.contentId().equals(rs.getString("content_id")) || !use.contentHash().equals(rs.getString("content_hash"))
                    || !use.imageUuid().equals(rs.getString("image_uuid")) || !use.imageHash().equals(rs.getString("image_hash"))
                    || !use.purpose().equals(rs.getString("purpose"))) return null;
            return new RightInterval(rs.getString("right_id"), instant(rs, "approved_at"), instant(rs, "revoked_at"));
        }, use.accountId(), use.bindingVersion(), use.contentId(), use.contentRevision(), use.contentHash(),
                use.imageUuid(), use.imageVersion(), use.imageHash(), use.purpose()).stream().filter(Objects::nonNull).toList();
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

    public record LossEvidence(ExactUse use, Instant lossInstant) { }

    public record Loss(String lossId, ExactUse use, String lossRightId, Instant lossInstant, Instant deadline, Status status,
                       String dispositionEvidence, Instant disposedAt) { }

    public enum Status {
        PENDING, MANUAL_REQUIRED, COVERAGE_RESTORED, NOT_PUBLISHED, ALREADY_ABSENT, COMPLIANT_REPLACEMENT,
        IMAGE_REMOVED, VERSION_RETAINED_HIDDEN;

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
