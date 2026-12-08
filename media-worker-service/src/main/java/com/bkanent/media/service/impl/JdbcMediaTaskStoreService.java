package com.bkanent.media.service.impl;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.model.MediaGenerateTaskRequest;
import com.bkanent.common.model.MediaImageFact;
import com.bkanent.common.model.MediaTaskResultDTO;
import com.bkanent.media.model.MediaBackgroundPermit;
import com.bkanent.media.model.MediaImageItemResult;
import com.bkanent.media.model.MediaImageItemResult.Attempt;
import com.bkanent.media.model.MediaImageItemResult.Outcome;
import com.bkanent.media.model.MediaImageItemResult.Status;
import com.bkanent.media.model.MediaTaskContext;
import com.bkanent.media.model.MediaTaskContext.RegenerationSource;
import com.bkanent.media.model.MediaTaskStatusEnum;
import com.bkanent.media.service.MediaBackgroundPermitSigner;
import com.bkanent.media.service.MediaTaskStoreService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;

import static com.bkanent.media.service.impl.MediaTaskStoreServiceImpl.requireBoundPermit;
import static com.bkanent.media.service.impl.MediaTaskStoreServiceImpl.requireOwnedBoundBatch;

/** Short transactions lock the batch before reading or changing its ledger. No external I/O holds the lock. */
public final class JdbcMediaTaskStoreService implements MediaTaskStoreService {
    private static final ObjectMapper LEDGER_JSON = new ObjectMapper().registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final Clock testClock;

    public JdbcMediaTaskStoreService(DataSource dataSource) {
        this(dataSource, null);
    }

    JdbcMediaTaskStoreService(DataSource dataSource, Clock testClock) {
        this.jdbc = new JdbcTemplate(dataSource);
        this.transactions = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        this.transactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        // A claim or attempt must commit before returning to the caller, even with an ambient transaction.
        this.transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.testClock = testClock;
    }

    @Override
    public MediaTaskResultDTO createQueuedTask(String taskId, MediaGenerateTaskRequest request,
                                               MediaBackgroundPermit permit) {
        requireExactPermit(taskId, request, permit);
        try {
            return transactions.execute(tx -> insertTask(taskId, request, permit, dbClock(), false, null).getResult());
        } catch (DuplicateKeyException duplicate) {
            if (batchExists(taskId)) throw new AuthzException(AuthzErrorCode.REPLAY_DETECTED);
            throw duplicate;
        }
    }

    @Override
    public boolean admitBoundBatch(String batchId, MediaGenerateTaskRequest request, MediaBackgroundPermit permit) {
        requireBoundPermit(batchId, request, permit);
        requireExactPermit(batchId, request, permit);
        try {
            return transactions.execute(tx -> {
                Clock clock = dbClock();
                requireActive(permit, clock);
                insertTask(batchId, request, permit, clock, true, null);
                return true;
            });
        } catch (DuplicateKeyException duplicate) {
            if (!batchExists(batchId)) throw duplicate;
            return inBatch(batchId, ledger -> {
                var existing = ledger.task();
                requireOwnedBoundBatch(existing, permit.ownerActorId());
                if (existing.getRegenerationSource() != null || !existing.getRequest().equals(request)) {
                    throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
                }
                return false; // Keep the originally admitted permit, time, and image IDs.
            });
        }
    }

    @Override
    public boolean admitRegeneration(String newBatchId, RegenerationSource source,
                                     MediaGenerateTaskRequest request, MediaBackgroundPermit permit) {
        requireBoundPermit(newBatchId, request, permit);
        requireExactPermit(newBatchId, request, permit);
        if (source == null || source.batchId() == null || source.imageUuid() == null
                || newBatchId.equals(source.batchId())) {
            throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        }
        try {
            return inBatch(source.batchId(), ledger -> {
                var original = ledger.task();
                requireOwnedBoundBatch(original, permit.ownerActorId());
                Clock clock = dbClock();
                requireActive(permit, clock);
                if (!original.regenerationRequest(source.imageUuid()).equals(request)) {
                    throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
                }
                String successor = jdbc.query("""
                        SELECT successor_batch_id FROM media_image_batch_successor
                        WHERE source_batch_id=? AND source_image_uuid=?
                        """, (rs, n) -> rs.getString(1), source.batchId(), source.imageUuid().toString())
                        .stream().findFirst().orElse(null);
                if (newBatchId.equals(successor)) return false;
                if (successor != null) throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);

                insertTask(newBatchId, request, permit, clock, true, source);
                jdbc.update("""
                        INSERT INTO media_image_batch_successor (source_batch_id, source_image_uuid, successor_batch_id)
                        VALUES (?, ?, ?)
                        """, source.batchId(), source.imageUuid().toString(), newBatchId);
                return true;
            });
        } catch (DuplicateKeyException duplicate) {
            if (!batchExists(newBatchId)) throw duplicate;
            // A concurrent independent submission or another source reused the proposed successor ID.
            requireOwnedBoundBatch(findTaskContext(newBatchId), permit.ownerActorId());
            throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        }
    }

    @Override
    public MediaTaskContext findOwnedBoundBatch(String batchId, String ownerActorId) {
        return inBatch(batchId, ledger -> {
            requireOwnedBoundBatch(ledger.task(), ownerActorId);
            expire(ledger);
            return ledger.task();
        });
    }

    @Override
    public MediaTaskResultDTO getTaskResult(String taskId, String ownerActorId, boolean businessWide) {
        return read(taskId, ownerActorId, businessWide).getResult();
    }

    @Override
    public List<MediaImageFact> getTaskImages(String taskId, String ownerActorId, boolean businessWide) {
        return read(taskId, ownerActorId, businessWide).getSuccessfulImages();
    }

    private MediaTaskContext read(String taskId, String ownerActorId, boolean businessWide) {
        return inBatch(taskId, ledger -> {
            var task = ledger.task();
            if (!businessWide && (ownerActorId == null || !ownerActorId.equals(task.getPermit().ownerActorId()))) {
                throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
            }
            expire(ledger);
            return task;
        });
    }

    @Override
    public MediaTaskContext findTaskContext(String taskId) {
        return inBatch(taskId, StoredTask::task); // Worker verifies exact permit before changing any state.
    }

    @Override
    public WorkerClaim claimQueuedTask(String taskId, MediaBackgroundPermit permit) {
        return inBatch(taskId, ledger -> {
            var task = ledger.task();
            if (permit == null || !permit.equals(task.getPermit())) {
                throw new AuthzException(AuthzErrorCode.AUTHENTICATION_FAILED);
            }
            if (expire(ledger) || !task.claim()) return null;
            UUID token = UUID.randomUUID();
            save(ledger, token);
            return new WorkerClaim(taskId, token, task);
        });
    }

    @Override
    public void settleExpiredDelivery(String taskId, MediaBackgroundPermit permit) {
        inBatch(taskId, ledger -> {
            if (permit == null || !permit.equals(ledger.task().getPermit())) {
                throw new AuthzException(AuthzErrorCode.AUTHENTICATION_FAILED);
            }
            expire(ledger);
            return null;
        });
    }

    @Override
    public Attempt startAttempt(WorkerClaim claim, int itemIndex) {
        return inBatch(claim.taskId(), ledger -> {
            if (!ownsClaim(ledger, claim) || expire(ledger)) return null;
            var attempt = ledger.task().startAttempt(itemIndex);
            if (attempt != null) save(ledger, claim.token());
            return attempt;
        });
    }

    @Override
    public boolean canUpload(WorkerClaim claim, int itemIndex, int attemptNumber) {
        return inBatch(claim.taskId(), ledger -> ownsClaim(ledger, claim) && !expire(ledger)
                && ledger.task().isAttemptRunning(itemIndex, attemptNumber));
    }

    @Override
    public void finishAttempt(WorkerClaim claim, int itemIndex, int attemptNumber, Outcome outcome,
                              String assetUrl, String sha256) {
        inBatch(claim.taskId(), ledger -> {
            var task = ledger.task();
            if (ownsClaim(ledger, claim) && !expire(ledger) && task.isAttemptRunning(itemIndex, attemptNumber)) {
                task.finishAttempt(itemIndex, attemptNumber, outcome, assetUrl, sha256);
                save(ledger, claim.token());
            }
            return null;
        });
    }

    @Override
    public MediaTaskResultDTO finishTask(WorkerClaim claim) {
        return inBatch(claim.taskId(), ledger -> {
            var task = ledger.task();
            if (ownsClaim(ledger, claim) && !expire(ledger)) {
                task.finishBatch();
                save(ledger, null);
            }
            return task.getResult();
        });
    }

    @Override
    public void markDispatchFailed(String taskId) {
        inBatch(taskId, ledger -> {
            ledger.task().markDispatchFailed();
            save(ledger, ledger.token());
            return null;
        });
    }

    private static boolean ownsClaim(StoredTask ledger, WorkerClaim claim) {
        return ledger.token() != null && ledger.token().equals(claim.token())
                && MediaTaskStatusEnum.RUNNING.name().equals(ledger.task().getResult().status());
    }

    private boolean expire(StoredTask ledger) {
        // The locked snapshot uses DB time read after acquiring the lock, not a worker's wall clock.
        if (ledger.task().isPermitActive()) return false;
        ledger.task().expireIfActive();
        save(ledger, null);
        return true;
    }

    private boolean batchExists(String batchId) {
        return Boolean.TRUE.equals(transactions.execute(tx -> jdbc.queryForObject(
                "SELECT COUNT(*) FROM media_image_batch WHERE batch_id=?", Integer.class, batchId) == 1));
    }

    private <T> T inBatch(String taskId, Function<StoredTask, T> operation) {
        if (taskId == null) throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        return transactions.execute(tx -> operation.apply(load(taskId)));
    }

    private StoredTask load(String taskId) {
        BatchRow row = jdbc.query("""
                SELECT bound_batch, request_json, permit_json, admitted_at_ms, result_json, claim_token
                FROM media_image_batch WHERE batch_id=? FOR UPDATE
                """, (rs, n) -> new BatchRow(rs.getBoolean(1), rs.getString(2), rs.getString(3), rs.getLong(4),
                rs.getString(5), rs.getString(6)), taskId).stream().findFirst()
                .orElseThrow(() -> new AuthzException(AuthzErrorCode.PERMISSION_DENIED));
        Map<Integer, List<Attempt>> attempts = new HashMap<>();
        jdbc.query("""
                SELECT item_index, attempt_number, started_at_ms, finished_at_ms, outcome
                FROM media_image_attempt WHERE batch_id=? ORDER BY item_index, attempt_number
                """, rs -> {
            Long finishedAt = rs.getObject(4, Long.class);
            attempts.computeIfAbsent(rs.getInt(1), index -> new ArrayList<>())
                    .add(new Attempt(rs.getInt(2), Instant.ofEpochMilli(rs.getLong(3)),
                            finishedAt == null ? null : Instant.ofEpochMilli(finishedAt), Outcome.valueOf(rs.getString(5))));
        }, taskId);
        List<MediaImageItemResult> items = jdbc.query("""
                SELECT item_index, angle, item_id, image_uuid, image_version, item_status, asset_url, sha256
                FROM media_image_batch_item WHERE batch_id=? ORDER BY item_index
                """, (rs, n) -> new MediaImageItemResult(rs.getInt(1), rs.getString(2), UUID.fromString(rs.getString(3)),
                UUID.fromString(rs.getString(4)), rs.getLong(5), Status.valueOf(rs.getString(6)),
                rs.getString(7), rs.getString(8), attempts.getOrDefault(rs.getInt(1), List.of())), taskId);
        RegenerationSource source = jdbc.query("""
                SELECT source_batch_id, source_image_uuid FROM media_image_batch_successor WHERE successor_batch_id=?
                """, (rs, n) -> new RegenerationSource(rs.getString(1), UUID.fromString(rs.getString(2))), taskId)
                .stream().findFirst().orElse(null);
        MediaTaskResultDTO result = decode(row.result(), MediaTaskResultDTO.class);
        var task = new MediaTaskContext(decode(row.request(), MediaGenerateTaskRequest.class),
                decode(row.permit(), MediaBackgroundPermit.class), dbClock(), row.bound(), source,
                row.admittedAt(), result, items);
        return new StoredTask(task, row.token() == null ? null : UUID.fromString(row.token()), result, items);
    }

    private MediaTaskContext insertTask(String id, MediaGenerateTaskRequest request, MediaBackgroundPermit permit,
                                        Clock clock, boolean bound, RegenerationSource source) {
        var task = new MediaTaskContext(id, request, permit, clock, bound, source);
        jdbc.update("""
                INSERT INTO media_image_batch (batch_id, bound_batch, request_json, permit_json, admitted_at_ms, result_json)
                VALUES (?, ?, ?, ?, ?, ?)
                """, id, bound, encode(request), encode(permit), task.getAdmittedAtMillis(), encode(task.getResult()));
        for (var item : task.getItems()) {
            jdbc.update("""
                    INSERT INTO media_image_batch_item
                        (batch_id, item_index, item_id, image_uuid, image_version, angle, item_status)
                    VALUES (?, ?, ?, ?, ?, ?, ?)
                    """, id, item.index(), item.itemId().toString(), item.imageUuid().toString(),
                    item.version(), item.angle(), item.status().name());
        }
        return task;
    }

    private void save(StoredTask original, UUID token) {
        var task = original.task();
        var result = task.getResult();
        String id = result.taskId();
        if (!result.equals(original.result()) || !java.util.Objects.equals(token, original.token())) {
            jdbc.update("UPDATE media_image_batch SET result_json=?, claim_token=? WHERE batch_id=?",
                    encode(result), token == null ? null : token.toString(), id);
        }
        for (var item : task.getItems()) {
            var previous = original.items().get(item.index());
            if (item.equals(previous)) continue;
            jdbc.update("""
                    UPDATE media_image_batch_item SET item_status=?, asset_url=?, sha256=?
                    WHERE batch_id=? AND item_index=?
                    """, item.status().name(), item.assetUrl(), item.sha256(), id, item.index());
            for (int i = 0; i < item.attempts().size(); i++) {
                var attempt = item.attempts().get(i);
                if (i == previous.attempts().size()) {
                    jdbc.update("""
                            INSERT INTO media_image_attempt (batch_id, item_index, attempt_number, started_at_ms, outcome)
                            VALUES (?, ?, ?, ?, ?)
                            """, id, item.index(), attempt.number(), attempt.startedAt().toEpochMilli(),
                            attempt.outcome().name());
                } else if (!attempt.equals(previous.attempts().get(i))) {
                    jdbc.update("""
                            UPDATE media_image_attempt SET finished_at_ms=?, outcome=?
                            WHERE batch_id=? AND item_index=? AND attempt_number=?
                            """, attempt.finishedAt().toEpochMilli(), attempt.outcome().name(), id, item.index(),
                            attempt.number());
                }
            }
        }
    }

    private Clock dbClock() {
        if (testClock != null) return Clock.fixed(testClock.instant(), ZoneOffset.UTC);
        // Combine the DB epoch second and DB fractional second, avoiding driver/session zone conversions.
        Long millis = jdbc.queryForObject("""
                SELECT UNIX_TIMESTAMP() * 1000.0 + FLOOR(EXTRACT(MICROSECOND FROM CURRENT_TIMESTAMP(6)) / 1000)
                """, Long.class);
        return Clock.fixed(Instant.ofEpochMilli(millis), ZoneOffset.UTC);
    }

    private static void requireExactPermit(String id, MediaGenerateTaskRequest request, MediaBackgroundPermit permit) {
        if (id == null || request == null || permit == null || !id.equals(permit.taskId())
                || !MediaBackgroundPermitSigner.requestHash(request).equals(permit.requestHash())) {
            throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        }
    }

    private static void requireActive(MediaBackgroundPermit permit, Clock clock) {
        if (clock.instant().getEpochSecond() >= permit.expiresAtEpochSecond()) {
            throw new AuthzException(AuthzErrorCode.EXPIRED);
        }
    }

    private static String encode(Object value) {
        try {
            return LEDGER_JSON.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot encode media ledger value");
        }
    }

    private static <T> T decode(String value, Class<T> type) {
        try {
            return LEDGER_JSON.readValue(value, type);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot read media ledger value");
        }
    }

    private record BatchRow(boolean bound, String request, String permit, long admittedAt, String result, String token) { }

    private record StoredTask(MediaTaskContext task, UUID token, MediaTaskResultDTO result,
                              List<MediaImageItemResult> items) { }
}
