package com.bkanent.marketing.campaign;

import com.bkanent.common.marketing.campaign.CampaignErrorCode;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Internal ledger for an authorized, exact human confirmation. The caller owns authorization and transactions.
 * Commit the claim before sending, send at most once using only the newly granted claim, and record the result
 * in a separate transaction. A ledger read or replay never grants permission to send.
 */
@Repository
public class DepartmentPublicationDeliveryLedger {
    private static final String READ_ATTEMPT = """
            SELECT attempt_id,receipt_id,task_id,message_id,actor_user_id,department_id,account_id,binding_version,platform,
                   plan_id,plan_version,snapshot_hash,content_id,content_revision,content_hash,
                   attempt_version,status,external_id,recorded_at,lease_expires_at
            FROM marketing_publication_delivery_attempt
            """;
    private static final String READ_USES = """
            SELECT right_id,image_uuid,image_version,image_hash,purpose
            FROM marketing_publication_delivery_use WHERE attempt_id=? ORDER BY image_uuid
            """;

    private final JdbcTemplate jdbc;

    public DepartmentPublicationDeliveryLedger(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Inserts the frozen facts and rights in the caller's transaction, or reads a matching committed attempt. */
    public Attempt createOrRead(Key key, Facts facts) {
        return create(key, facts, false,null);
    }

    /** A linked resend must insert a new attempt; an unrelated attempt can never be adopted as its result. */
    Attempt createNew(Key key, Facts facts) {
        return create(key, facts, true,null);
    }

    // 只在原新建事务内产出归属证；旧键重放经过上方/下方既有防重，不用于补录。
    Attempt createWithStationOrigin(Key key,Facts facts,java.util.function.Consumer<Attempt> capture){
        return create(key,facts,false,Objects.requireNonNull(capture));
    }

    private Attempt create(Key key, Facts facts, boolean requireNew,java.util.function.Consumer<Attempt> capture) {
        requireTransaction();
        Objects.requireNonNull(facts);
        String attemptId = UUID.randomUUID().toString();
        String receiptId = UUID.randomUUID().toString();
        // Lock duplicate keys exclusively without changing any facts. Do not infer insertion from the driver's affected-row mode.
        jdbc.update("""
                INSERT INTO marketing_publication_delivery_attempt
                    (attempt_id,receipt_id,task_id,message_id,actor_user_id,department_id,account_id,binding_version,
                     platform,plan_id,plan_version,snapshot_hash,content_id,content_revision,content_hash,status,attempt_version)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,'PENDING',1)
                ON DUPLICATE KEY UPDATE attempt_id=attempt_id
                """, attemptId, receiptId, key.taskId(), key.messageId(), facts.actorUserId(), facts.departmentId(),
                facts.accountId(), facts.bindingVersion(), facts.platform(), facts.planId(), facts.planVersion(),
                facts.snapshotHash(), facts.contentId(), facts.contentRevision(), facts.contentHash());
        var storedAttempt = jdbc.query("""
                SELECT attempt_id FROM marketing_publication_delivery_attempt WHERE task_id=? AND message_id=? FOR UPDATE
                """, (rs, row) -> rs.getString(1), key.taskId(), key.messageId()).stream().findFirst()
                .orElseThrow(() -> new IllegalStateException("publication delivery identity collision"));
        if (!attemptId.equals(storedAttempt)) {
            Attempt existing = read(key, true).orElseThrow();
            if (requireNew || !existing.facts().equals(facts)) {
                throw CampaignDomainException.conflict(CampaignErrorCode.REQUEST_ID_CONFLICT,
                        "publication confirmation already has different delivery facts");
            }
            return existing;
        }
        for (RightUse use : facts.uses()) {
            jdbc.update("""
                    INSERT INTO marketing_publication_delivery_use(attempt_id,right_id,image_uuid,image_version,image_hash,purpose)
                    VALUES (?,?,?,?,?,?)
                    """, attemptId, use.rightId(), use.imageUuid(), use.imageVersion(), use.imageHash(), use.purpose());
        }
        var created=read(key, true).orElseThrow();
        if(capture!=null)capture.accept(created);
        return created;
    }

    /** Internal read; the caller must check access and the exact human command before exposing the result. */
    public Optional<Attempt> find(Key key) {
        return read(key, false);
    }

    /** The only transition that grants a send. Even an expired claim can never be claimed again. */
    public Optional<Claim> claim(Key key, Duration lease) {
        requireTransaction();
        long leaseMicros = micros(lease);
        if (leaseMicros == 0) throw new IllegalArgumentException("publication lease must be positive");
        if (!lock(key)) return Optional.empty();
        String token = UUID.randomUUID().toString();
        int changed = jdbc.update("""
                UPDATE marketing_publication_delivery_attempt
                SET status='CLAIMED', attempt_version=attempt_version+1, lease_token=?,
                    lease_expires_at=TIMESTAMPADD(MICROSECOND, ?, CURRENT_TIMESTAMP(6))
                WHERE task_id=? AND message_id=? AND status='PENDING' AND attempt_version=1
                """, token, leaseMicros, key.taskId(), key.messageId());
        if (changed == 0) return Optional.empty();
        Claim claimed = jdbc.queryForObject("""
                SELECT attempt_version,lease_expires_at FROM marketing_publication_delivery_attempt
                WHERE task_id=? AND message_id=?
                """, (rs, row) -> new Claim(key, token, rs.getLong(1), rs.getTimestamp(2).toInstant()),
                key.taskId(), key.messageId());
        return Optional.of(claimed);
    }

    public boolean isCurrentClaim(Claim claim) {
        return isCurrentClaim(claim, Duration.ZERO);
    }

    /** Checks the original fence and usable lease after obtaining the row lock, using database time. */
    public boolean isCurrentClaim(Claim claim, Duration minimumRemaining) {
        requireTransaction();
        long remainingMicros = micros(minimumRemaining);
        Key key = claim.key();
        if (!lock(key)) return false;
        return !jdbc.query("""
                SELECT attempt_id FROM marketing_publication_delivery_attempt
                WHERE task_id=? AND message_id=? AND status='CLAIMED' AND attempt_version=? AND lease_token=?
                  AND lease_expires_at>TIMESTAMPADD(MICROSECOND, ?, CURRENT_TIMESTAMP(6)) FOR UPDATE
                """, (rs, row) -> rs.getString(1), key.taskId(), key.messageId(), claim.attemptVersion(), claim.token(),
                remainingMicros).isEmpty();
    }

    /** The ID must come from the provider. Missing or unsafe IDs never change a definite outcome. */
    public boolean finalizeClaim(Claim claim, Outcome outcome, String externalId) {
        requireTransaction();
        Objects.requireNonNull(outcome);
        Key key = claim.key();
        if (!lock(key)) return false;
        String safeId = outcome == Outcome.SUCCEEDED && externalId != null && externalId.matches("[A-Za-z0-9_-]{1,128}")
                ? externalId : null;
        return jdbc.update("""
                UPDATE marketing_publication_delivery_attempt
                SET status=?, attempt_version=attempt_version+1, lease_token=NULL, external_id=?, recorded_at=CURRENT_TIMESTAMP(6)
                WHERE task_id=? AND message_id=? AND status='CLAIMED' AND attempt_version=? AND lease_token=?
                  AND lease_expires_at>CURRENT_TIMESTAMP(6)
                """, outcome.name(), safeId, key.taskId(), key.messageId(), claim.attemptVersion(), claim.token()) == 1;
    }

    /** Recovery of a timed-out claim records uncertainty on the original attempt; it never grants a send. */
    public boolean expireClaim(Key key) {
        requireTransaction();
        if (!lock(key)) return false;
        return jdbc.update("""
                UPDATE marketing_publication_delivery_attempt
                SET status='OUTCOME_UNKNOWN', attempt_version=attempt_version+1, lease_token=NULL, recorded_at=CURRENT_TIMESTAMP(6)
                WHERE task_id=? AND message_id=? AND status='CLAIMED' AND lease_expires_at<=CURRENT_TIMESTAMP(6)
                """, key.taskId(), key.messageId()) == 1;
    }

    Optional<Attempt> findById(String attemptId) {
        return read(" WHERE attempt_id=?", false, attemptId);
    }

    Optional<Attempt> lockById(String attemptId) {
        requireTransaction();
        return read(" WHERE attempt_id=?", true, attemptId);
    }

    private Optional<Attempt> read(Key key, boolean forUpdate) {
        return read(" WHERE task_id=? AND message_id=?", forUpdate, key.taskId(), key.messageId());
    }

    private Optional<Attempt> read(String where, boolean forUpdate, Object... params) {
        String suffix = forUpdate ? " FOR UPDATE" : "";
        return jdbc.query(READ_ATTEMPT + where + suffix, (rs, row) -> {
            String attemptId = rs.getString("attempt_id");
            List<RightUse> uses = jdbc.query(READ_USES + suffix, (use, ignored) -> new RightUse(use.getString("right_id"),
                    use.getString("image_uuid"), use.getLong("image_version"), use.getString("image_hash"), use.getString("purpose")),
                    attemptId);
            var facts = new Facts(rs.getLong("actor_user_id"), rs.getLong("department_id"), rs.getLong("account_id"),
                    rs.getLong("binding_version"), rs.getString("platform"), rs.getString("plan_id"), rs.getLong("plan_version"),
                    rs.getString("snapshot_hash"), rs.getString("content_id"), rs.getLong("content_revision"),
                    rs.getString("content_hash"), uses);
            var storedKey = new Key(rs.getString("task_id"), rs.getString("message_id"));
            return new Attempt(attemptId, rs.getString("receipt_id"), rs.getLong("attempt_version"),
                    Status.valueOf(rs.getString("status")), rs.getString("external_id"), readInstant(rs, "recorded_at"),
                    readInstant(rs, "lease_expires_at"), storedKey, facts);
        }, params).stream().findFirst();
    }

    private boolean lock(Key key) {
        // MySQL fixes CURRENT_TIMESTAMP at statement start. Do not start the time-sensitive statement while blocked on this lock.
        return !jdbc.query("""
                SELECT attempt_id FROM marketing_publication_delivery_attempt WHERE task_id=? AND message_id=? FOR UPDATE
                """, (rs, row) -> rs.getString(1), key.taskId(), key.messageId()).isEmpty();
    }

    private void requireTransaction() {
        if (!TransactionSynchronizationManager.isActualTransactionActive()
                || !TransactionSynchronizationManager.hasResource(jdbc.getDataSource())
                || TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
            throw new IllegalTransactionStateException("publication delivery requires the caller's write transaction");
        }
    }

    private static Instant readInstant(ResultSet rs, String column) throws SQLException {
        var timestamp = rs.getTimestamp(column);
        return timestamp == null ? null : timestamp.toInstant();
    }

    private static long micros(Duration duration) {
        if (duration.isNegative()) throw new IllegalArgumentException("publication duration cannot be negative");
        long nanos = duration.toNanos();
        return nanos == 0 ? 0 : 1 + (nanos - 1) / 1_000;
    }

    private static void require(boolean valid) {
        if (!valid) throw CampaignDomainException.invalid("invalid publication delivery facts");
    }

    private static boolean id(String value, int limit) {
        return value != null && value.length() <= limit && value.matches("[\\x21-\\x7e]+");
    }

    private static boolean hash(String value) {
        return value != null && value.matches("[a-f0-9]{64}");
    }

    public enum Status { PENDING, CLAIMED, SUCCEEDED, FAILED, OUTCOME_UNKNOWN, ENQUEUED }

    public enum Outcome { SUCCEEDED, FAILED, OUTCOME_UNKNOWN, ENQUEUED }

    public record Key(String taskId, String messageId) {
        public Key {
            require(id(taskId, 128) && id(messageId, 128));
        }
    }

    public record Facts(long actorUserId, long departmentId, long accountId, long bindingVersion, String platform,
                        String planId, long planVersion, String snapshotHash, String contentId, long contentRevision,
                        String contentHash, List<RightUse> uses) {
        public Facts {
            require(actorUserId > 0 && departmentId > 0 && accountId > 0 && bindingVersion > 0
                    && planVersion > 0 && contentRevision > 0 && id(platform, 32) && id(planId, 128)
                    && hash(snapshotHash) && id(contentId, 40) && hash(contentHash) && uses != null && !uses.isEmpty());
            var images = new HashSet<String>();
            var rights = new HashSet<String>();
            for (RightUse use : uses) {
                require(use != null && images.add(use.imageUuid()) && rights.add(use.rightId()));
            }
            uses = uses.stream().sorted(Comparator.comparing(RightUse::imageUuid)).toList();
        }
    }

    public record RightUse(String rightId, String imageUuid, long imageVersion, String imageHash, String purpose) {
        public RightUse {
            require(id(rightId, 36) && imageUuid != null && imageUuid.matches("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")
                    && imageVersion > 0 && hash(imageHash) && id(purpose, 40));
        }
    }

    public record Attempt(String attemptId, String receiptId, long attemptVersion, Status status, String externalId,
                          Instant recordedAt, Instant leaseExpiresAt, Key key, Facts facts) { }

    public record Claim(Key key, String token, long attemptVersion, Instant expiresAt) { }
}
