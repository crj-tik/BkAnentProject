package com.bkanent.marketing.campaign;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import static com.bkanent.marketing.campaign.PublicationRightsDispositionLedger.*;
import static com.bkanent.marketing.campaign.PublicationRightsDispositionLedger.DisplayState.*;

/** LR-223/224: authority for the registered ON_SITE projection only, not a publisher or a channel adapter. */
@Repository
@ConditionalOnProperty(prefix = "marketing.publication-loss", name = "worker-enabled", havingValue = "true")
public class PublicationOnSiteDisplay implements OnSiteDisplay {
    private static final DisplayObservation UNRESOLVED = new DisplayObservation(UNKNOWN, null, null);
    private static final String NOT_PUBLISHED = """
            SELECT 1 FROM marketing_publication_delivery_correction c
            WHERE c.attempt_id=a.attempt_id AND c.attempt_version=a.attempt_version
              AND c.previous_status=a.status AND c.decision='NOT_PUBLISHED'
            """;

    private final JdbcTemplate jdbc;
    private final DepartmentPublicationDeliveryLedger delivery;

    public PublicationOnSiteDisplay(JdbcTemplate jdbc, DepartmentPublicationDeliveryLedger delivery) {
        this.jdbc = jdbc;
        this.delivery = delivery;
    }

    /**
     * Trusted platform presentation seam, not exposed over HTTP/RPC. The caller must attest this exact version is
     * the platform's current display and its actual removal granularity. No platform feed calls this today.
     * Registration additionally requires a real, successful, non-corrected receipt for the exact ON_SITE target;
     * all image membership comes from its frozen delivery uses. An empty fence permits only creation or an exact replay.
     */
    @Transactional
    public Optional<Revision> register(Registration registration, Optional<Revision> expectedCurrent) {
        requireWriteTransaction();
        Objects.requireNonNull(registration);
        Objects.requireNonNull(expectedCurrent);
        var attempt = lockSuccessfulSiteAttempt(registration.attemptId(), registration.accountId(),
                registration.targetId(), registration.receiptId());
        if (attempt.isEmpty() || !lockActiveBinding(attempt.get().facts())) return Optional.empty();
        var publishedAt = attempt.get().recordedAt();
        long account = registration.accountId();
        String target = registration.targetId();
        var current = lockHead(account, target);
        var retained = lockVersion(registration.attemptId(), account, target);
        if (retained.isPresent()) {
            // Idempotent while this is still the same visible version; never restore a hidden or superseded version.
            var row = retained.get();
            return current.filter(h -> h.attemptId().equals(registration.attemptId()) && row.hiddenAt() == null
                            && row.mode() == registration.mode() && row.publishedAt().equals(publishedAt))
                    .map(Head::revision);
        }
        if (!current.map(Head::revision).equals(expectedCurrent)) return Optional.empty();
        if (current.isPresent()) {
            var previous = lockVersion(current.get().attemptId(), account, target);
            if (previous.isEmpty() || !previous.get().publishedAt().isBefore(publishedAt)) return Optional.empty();
        }

        jdbc.update("""
                INSERT INTO marketing_publication_site_version(attempt_id,account_id,target_id,published_at,display_mode)
                VALUES (?,?,?,?,?)
                """, registration.attemptId(), account, target, Timestamp.from(publishedAt), registration.mode().name());
        int registered = jdbc.update("""
                INSERT INTO marketing_publication_site_image(attempt_id,image_uuid)
                SELECT attempt_id,image_uuid FROM marketing_publication_delivery_use WHERE attempt_id=?
                """, registration.attemptId());
        if (registered != attempt.get().facts().uses().size()) {
            throw new IllegalStateException("on-site display membership changed while registering");
        }
        var next = nextRevision(current.map(Head::revision).orElse(null));
        if (current.isEmpty()) {
            jdbc.update("""
                    INSERT INTO marketing_publication_site_head(account_id,target_id,attempt_id,display_revision,revision_token)
                    VALUES (?,?,?,?,?)
                    """, account, target, registration.attemptId(), next.number(), next.token());
        } else {
            var previous = current.get();
            if (!moveHead(account, target, previous, registration.attemptId(), next)) {
                throw new IllegalStateException("locked on-site display head changed while registering");
            }
            // Keep earlier rights-loss evidence for a version that had already been hidden.
            jdbc.update("""
                    UPDATE marketing_publication_site_version
                    SET hidden_at=CURRENT_TIMESTAMP(6),hidden_reason='SUPERSEDED',hide_evidence=?
                    WHERE attempt_id=? AND account_id=? AND target_id=? AND hidden_at IS NULL
                    """, next.token(), previous.attemptId(), account, target);
        }
        return Optional.of(next);
    }

    /** Fence for the trusted registration caller, including when the current version was hidden. */
    public Optional<Revision> readRevision(long accountId, String targetId) {
        requireTarget(accountId, targetId);
        return jdbc.query("""
                SELECT display_revision,revision_token FROM marketing_publication_site_head WHERE account_id=? AND target_id=?
                """, (rs, row) -> readRevision(rs), accountId, targetId).stream().findFirst();
    }

    /** Consistent visible membership for a trusted renderer, after its own access check. Never use archival reads to render. */
    public Optional<CurrentDisplay> readCurrent(long accountId, String targetId) {
        requireTarget(accountId, targetId);
        return jdbc.query("""
                SELECT h.display_revision,h.revision_token,a.attempt_id,a.receipt_id,a.plan_id,a.plan_version,
                       a.snapshot_hash,a.content_id,a.content_revision,a.content_hash,v.display_mode,
                       ca.platform AS account_platform,ca.data_mode,ca.external_account_ref,ch.external_user_id,a.external_id,
                       u.image_uuid,u.image_version,u.image_hash
                FROM marketing_publication_site_head h
                JOIN marketing_publication_site_version v ON v.attempt_id=h.attempt_id AND v.hidden_at IS NULL
                JOIN marketing_publication_delivery_attempt a ON a.attempt_id=v.attempt_id AND a.recorded_at=v.published_at
                  AND a.account_id=h.account_id AND a.external_id=h.target_id AND a.status='SUCCEEDED' AND a.platform='ON_SITE'
                JOIN marketing_campaign_account ca ON ca.id=h.account_id AND ca.platform='ON_SITE' AND ca.data_mode='REAL' AND ca.active=1
                JOIN marketing_department_channel ch ON ch.account_id=ca.id AND ch.department_id=a.department_id
                  AND ch.binding_version=a.binding_version AND ch.external_user_id=ca.external_account_ref AND ch.active=1
                LEFT JOIN marketing_publication_site_image i ON i.attempt_id=v.attempt_id AND i.hidden_at IS NULL
                LEFT JOIN marketing_publication_delivery_use u ON u.attempt_id=i.attempt_id AND u.image_uuid=i.image_uuid
                WHERE h.account_id=? AND h.target_id=? AND NOT EXISTS (
                """ + NOT_PUBLISHED + ") ORDER BY u.image_uuid", rs -> {
            if (!rs.next()) return Optional.empty();
            // Legacy account columns can fold case in SQL; the renderer must enforce the same exact binding as writes.
            String accountRef = rs.getString("external_account_ref");
            if (!ON_SITE.equals(rs.getString("account_platform")) || !"REAL".equals(rs.getString("data_mode"))
                    || accountRef == null || accountRef.isBlank() || !accountRef.equals(rs.getString("external_user_id"))
                    || !targetId.equals(rs.getString("external_id"))) return Optional.empty();
            var revision = readRevision(rs);
            String attempt = rs.getString("attempt_id"), receipt = rs.getString("receipt_id");
            String plan = rs.getString("plan_id"), snapshot = rs.getString("snapshot_hash");
            String content = rs.getString("content_id"), hash = rs.getString("content_hash");
            long planVersion = rs.getLong("plan_version"), contentRevision = rs.getLong("content_revision");
            Mode mode = Mode.valueOf(rs.getString("display_mode"));
            var images = new ArrayList<VisibleImage>();
            do {
                String image = rs.getString("image_uuid");
                if (image != null) images.add(new VisibleImage(image, rs.getLong("image_version"), rs.getString("image_hash")));
            } while (rs.next());
            return Optional.of(new CurrentDisplay(revision, attempt, receipt, plan, planVersion, snapshot,
                    content, contentRevision, hash, mode, List.copyOf(images)));
        }, accountId, targetId);
    }

    @Override
    public DisplayObservation inspect(ExactUse use) {
        requireWriteTransaction();
        return lockDisplay(use).map(FencedDisplay::observation).orElse(UNRESOLVED);
    }

    @Override
    public Optional<String> removeExact(ExactUse use, DisplayObservation observed) {
        requireWriteTransaction();
        if (observed == null || (observed.state() != EXACT_IMAGE && observed.state() != EXACT_INDIVISIBLE_VERSION)) {
            return Optional.empty();
        }
        var display = lockDisplay(use).filter(row -> row.observation().equals(observed));
        if (display.isEmpty()) return Optional.empty();
        var next = nextRevision(display.get().head().revision());
        if (!moveHead(use.accountId(), use.externalId(), display.get().head(), use.attemptId(), next)) return Optional.empty();
        // The head, version and exact image row are locked. A mismatch here rolls back the head CAS with the ledger.
        int hidden = switch (observed.state()) {
            case EXACT_IMAGE -> jdbc.update("""
                    UPDATE marketing_publication_site_image SET hidden_at=CURRENT_TIMESTAMP(6),hide_evidence=?
                    WHERE attempt_id=? AND image_uuid=? AND hidden_at IS NULL AND EXISTS (
                        SELECT 1 FROM marketing_publication_delivery_use u WHERE u.attempt_id=? AND u.image_uuid=?
                          AND u.image_version=? AND u.image_hash=? AND u.purpose=? AND u.right_id=?
                    )
                    """, next.token(), use.attemptId(), use.imageUuid(), use.attemptId(), use.imageUuid(), use.imageVersion(),
                    use.imageHash(), use.purpose(), use.originalRightId());
            case EXACT_INDIVISIBLE_VERSION -> jdbc.update("""
                    UPDATE marketing_publication_site_version
                    SET hidden_at=CURRENT_TIMESTAMP(6),hidden_reason='RIGHTS_LOSS',hide_evidence=?
                    WHERE attempt_id=? AND account_id=? AND target_id=? AND display_mode='INDIVISIBLE_VERSION' AND hidden_at IS NULL
                    """, next.token(), use.attemptId(), use.accountId(), use.externalId());
            default -> throw new IllegalStateException("on-site removal requires an exact observation");
        };
        if (hidden != 1) throw new IllegalStateException("locked on-site display item changed while hiding");
        return Optional.of(next.token());
    }

    private Optional<FencedDisplay> lockDisplay(ExactUse use) {
        if (use == null || !ON_SITE.equals(use.platform()) || use.accountId() < 1 || !validTarget(use.externalId())
                || !validToken(use.attemptId()) || !validToken(use.receiptId())) return Optional.empty();
        var attempt = lockSuccessfulSiteAttempt(use.attemptId(), use.accountId(), use.externalId(), use.receiptId());
        if (attempt.isEmpty() || !matchesUse(attempt.get(), use) || !lockActiveBinding(attempt.get().facts())) {
            return Optional.empty();
        }
        var head = lockHead(use.accountId(), use.externalId());
        if (head.isEmpty()) return Optional.empty();
        var version = lockVersion(use.attemptId(), use.accountId(), use.externalId());
        if (version.isEmpty() || !version.get().publishedAt().equals(use.publishedAt())) return Optional.empty();
        var image = lockImage(use.attemptId(), use.imageUuid());
        if (image.isEmpty()) return Optional.empty();

        var v = version.get();
        var i = image.get();
        var h = head.get();
        boolean current = h.attemptId().equals(use.attemptId());
        String evidence = switch (v.hiddenReason() == null ? "" : v.hiddenReason()) {
            case "SUPERSEDED" -> current ? null : v.evidence();
            case "RIGHTS_LOSS" -> v.mode() == Mode.INDIVISIBLE_VERSION ? v.evidence() : null;
            default -> null;
        };
        if (v.hiddenAt() != null && validToken(evidence)) {
            return Optional.of(new FencedDisplay(h, new DisplayObservation(ALREADY_ABSENT, null, evidence)));
        }
        if (!current || v.hiddenAt() != null) return Optional.empty();
        if (i.hiddenAt() != null) {
            return v.mode() == Mode.IMAGE_ROWS && validToken(i.evidence())
                    ? Optional.of(new FencedDisplay(h, new DisplayObservation(ALREADY_ABSENT, null, i.evidence())))
                    : Optional.empty();
        }
        var state = v.mode() == Mode.IMAGE_ROWS ? EXACT_IMAGE : EXACT_INDIVISIBLE_VERSION;
        return Optional.of(new FencedDisplay(h, new DisplayObservation(state, h.revision().fence(use.imageUuid()), null)));
    }

    private Optional<DepartmentPublicationDeliveryLedger.Attempt> lockSuccessfulSiteAttempt(
            String attemptId, long accountId, String target, String receiptId) {
        return delivery.lockById(attemptId).filter(a -> a.status() == DepartmentPublicationDeliveryLedger.Status.SUCCEEDED
                        && a.attemptId().equals(attemptId) && a.receiptId().equals(receiptId) && a.recordedAt() != null
                        && a.facts().accountId() == accountId && ON_SITE.equals(a.facts().platform()) && target.equals(a.externalId()))
                .filter(a -> jdbc.query("""
                        SELECT correction_id FROM marketing_publication_delivery_correction
                        WHERE attempt_id=? AND attempt_version=? AND previous_status='SUCCEEDED' AND decision='NOT_PUBLISHED'
                        FOR UPDATE
                        """, (rs, row) -> rs.getString(1), a.attemptId(), a.attemptVersion()).isEmpty());
    }

    private boolean lockActiveBinding(DepartmentPublicationDeliveryLedger.Facts facts) {
        // Same attempt -> account -> channel order as disposition. Legacy account collation can fold case.
        var account = jdbc.query("""
                SELECT platform,external_account_ref,data_mode,active FROM marketing_campaign_account WHERE id=? FOR UPDATE
                """, (rs, row) -> ON_SITE.equals(rs.getString(1)) && "REAL".equals(rs.getString(3)) && rs.getInt(4) == 1
                ? rs.getString(2) : "", facts.accountId()).stream().findFirst().filter(ref -> !ref.isBlank());
        return account.isPresent() && jdbc.query("""
                SELECT department_id,binding_version,external_user_id,active FROM marketing_department_channel
                WHERE account_id=? FOR UPDATE
                """, (rs, row) -> rs.getLong(1) == facts.departmentId() && rs.getLong(2) == facts.bindingVersion()
                && account.get().equals(rs.getString(3)) && rs.getInt(4) == 1, facts.accountId()).equals(List.of(true));
    }

    private static boolean matchesUse(DepartmentPublicationDeliveryLedger.Attempt attempt, ExactUse use) {
        var facts = attempt.facts();
        return facts.actorUserId() == use.originalPublisherId() && facts.departmentId() == use.departmentId()
                && facts.bindingVersion() == use.bindingVersion() && facts.planId().equals(use.planId())
                && facts.planVersion() == use.planVersion() && facts.snapshotHash().equals(use.snapshotHash())
                && facts.contentId().equals(use.contentId()) && facts.contentRevision() == use.contentRevision()
                && facts.contentHash().equals(use.contentHash()) && attempt.recordedAt().equals(use.publishedAt())
                && facts.uses().stream().anyMatch(i -> i.imageUuid().equals(use.imageUuid()) && i.imageVersion() == use.imageVersion()
                        && i.imageHash().equals(use.imageHash()) && i.purpose().equals(use.purpose())
                        && i.rightId().equals(use.originalRightId()));
    }

    private Optional<Head> lockHead(long account, String target) {
        return jdbc.query("""
                SELECT attempt_id,display_revision,revision_token FROM marketing_publication_site_head
                WHERE account_id=? AND target_id=? FOR UPDATE
                """, (rs, row) -> new Head(rs.getString("attempt_id"), readRevision(rs)), account, target).stream().findFirst();
    }

    private Optional<Version> lockVersion(String attempt, long account, String target) {
        return jdbc.query("""
                SELECT published_at,display_mode,hidden_at,hidden_reason,hide_evidence FROM marketing_publication_site_version
                WHERE attempt_id=? AND account_id=? AND target_id=? FOR UPDATE
                """, (rs, row) -> new Version(instant(rs, "published_at"), Mode.valueOf(rs.getString("display_mode")),
                instant(rs, "hidden_at"), rs.getString("hidden_reason"), rs.getString("hide_evidence")), attempt, account, target)
                .stream().findFirst();
    }

    private Optional<Image> lockImage(String attempt, String image) {
        return jdbc.query("""
                SELECT hidden_at,hide_evidence FROM marketing_publication_site_image WHERE attempt_id=? AND image_uuid=? FOR UPDATE
                """, (rs, row) -> new Image(instant(rs, "hidden_at"), rs.getString("hide_evidence")), attempt, image)
                .stream().findFirst();
    }

    private boolean moveHead(long account, String target, Head previous, String nextAttempt, Revision next) {
        return jdbc.update("""
                UPDATE marketing_publication_site_head SET attempt_id=?,display_revision=?,revision_token=?
                WHERE account_id=? AND target_id=? AND attempt_id=? AND display_revision=? AND revision_token=?
                """, nextAttempt, next.number(), next.token(), account, target, previous.attemptId(),
                previous.revision().number(), previous.revision().token()) == 1;
    }

    private static Revision nextRevision(Revision previous) {
        return new Revision(previous == null ? 1 : Math.incrementExact(previous.number()), UUID.randomUUID().toString());
    }

    private static Revision readRevision(ResultSet rs) throws SQLException {
        return new Revision(rs.getLong("display_revision"), rs.getString("revision_token"));
    }

    private static Instant instant(ResultSet rs, String name) throws SQLException {
        var timestamp = rs.getTimestamp(name);
        return timestamp == null ? null : timestamp.toInstant();
    }

    private void requireWriteTransaction() {
        if (!TransactionSynchronizationManager.isActualTransactionActive()
                || !TransactionSynchronizationManager.hasResource(jdbc.getDataSource())
                || TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
            throw new IllegalTransactionStateException("on-site display requires the Marketing JDBC write transaction");
        }
    }

    private static void requireTarget(long account, String target) {
        if (account < 1 || !validTarget(target)) throw new IllegalArgumentException("invalid on-site display target");
    }

    private static boolean validTarget(String value) {
        return value != null && value.matches("[A-Za-z0-9_-]{1,128}");
    }

    private static boolean validToken(String value) {
        return value != null && value.matches("[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}");
    }

    public enum Mode { IMAGE_ROWS, INDIVISIBLE_VERSION }

    public record Registration(long accountId, String targetId, String attemptId, String receiptId, Mode mode) {
        public Registration {
            requireTarget(accountId, targetId);
            if (!validToken(attemptId) || !validToken(receiptId)) throw new IllegalArgumentException("invalid on-site receipt key");
            Objects.requireNonNull(mode);
        }
    }

    public record Revision(long number, String token) {
        public Revision {
            if (number < 1 || !validToken(token)) throw new IllegalArgumentException("invalid on-site display revision");
        }

        private String fence(String imageUuid) { return number + ":" + token + ":" + imageUuid; }
    }

    public record CurrentDisplay(Revision revision, String attemptId, String receiptId, String planId, long planVersion,
                                 String snapshotHash, String contentId, long contentRevision, String contentHash,
                                 Mode mode, List<VisibleImage> images) { }

    public record VisibleImage(String imageUuid, long imageVersion, String imageHash) { }

    private record Head(String attemptId, Revision revision) { }
    private record Version(Instant publishedAt, Mode mode, Instant hiddenAt, String hiddenReason, String evidence) { }
    private record Image(Instant hiddenAt, String evidence) { }
    private record FencedDisplay(Head head, DisplayObservation observation) { }
}
