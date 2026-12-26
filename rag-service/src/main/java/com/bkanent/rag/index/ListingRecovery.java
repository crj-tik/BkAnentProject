package com.bkanent.rag.index;

import com.bkanent.common.rag.*;
import com.bkanent.rag.security.http.RagHttpDeadline;
import com.bkanent.rag.storage.ElasticsearchProjectionStore;
import com.bkanent.rag.storage.SpringAiMilvusDocumentStore;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.Callable;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 独占恢复实例。管理接口沿用原有签名与用户权限，仅临时允许已核验事件的写入。 */
public final class ListingRecovery {
    private static final Logger LOG = LoggerFactory.getLogger(ListingRecovery.class);
    private final Map<String, ListingRestartAudit> audits;
    private String inspectedSpace;
    private final Supplier<ElasticsearchProjectionStore> keyword;
    private final Supplier<SpringAiMilvusDocumentStore> vector;
    private final Clock clock;
    private boolean busy;
    private boolean inFlight;
    private long generation;
    private final ThreadLocal<Boolean> writing = new ThreadLocal<>();
    private final Map<String, ListingRestartAudit.Ticket> pending = new HashMap<>();
    private volatile Instant expires = Instant.MIN;

    public ListingRecovery(Map<String, ListingRestartAudit> audits, Supplier<ElasticsearchProjectionStore> keyword,
            Supplier<SpringAiMilvusDocumentStore> vector, Clock clock) {
        this.audits = Map.copyOf(audits);
        this.keyword = keyword;
        this.vector = vector;
        this.clock = clock;
        // 启动只查控制库，拒绝未知来源、损坏或无事件的账本，不触发模型和补偿。
        this.audits.values().forEach(ListingRestartAudit::verifyRecoveryLedger);
    }

    public RagSpaceInspection inspect(Supplier<RagSpaceInspection> probes) {
        enter();
        try {
            expires = Instant.MIN;
            pending.clear();
            Instant started = clock.instant();
            var result = probes.get();
            if (!result.ready()) return result;
            inspectedSpace = result.spaceId();
            var audit = audits.get(inspectedSpace);
            if (audit == null) throw blocked("listingRecoveryPlan");
            long deadline = RagHttpDeadline.capture(Duration.ofMinutes(2));
            try (var ignored = RagHttpDeadline.until(deadline, () -> RagHttpDeadline.remainingNanos(deadline))) {
                pending.putAll(audit.recoveryPlan(keyword.get(), vector.get()));
                RagHttpDeadline.remainingNanos(deadline);
            }
            expires = started.plusSeconds(60);
            requireCurrent();
            boolean verified = pending.isEmpty();
            LOG.info("listing-recovery phase={} pending={} space={}", verified ? "verified" : "inspected", pending.size(), inspectedSpace);
            // 全量核验通过也不对外就绪，必须停机并经 resume 独立复核。
            return new RagSpaceInspection(result.contractVersion(), result.requestId(), result.spaceId(),
                    result.ownerDomain(), result.policyVersion(), result.schemaVersion(), result.embeddingModelVersion(),
                    result.dimension(), false, List.of(new RagStageFailure(verified ? RagStage.SPACE : RagStage.LEDGER,
                    RagErrorCode.SPACE_NOT_READY)));
        } catch (RagException failure) { throw failure; }
        catch (RuntimeException failure) { throw blocked("listingRecoveryAudit"); }
        finally { leave(); }
    }

    RagIndexStatus replay(RagReplayRequest request, Supplier<RagIndexStatus> action) {
        if (request.eventId() == null) throw new RagException(RagErrorCode.INVALID_ARGUMENT, "eventId");
        enter();
        try {
            requireCurrent();
            // 不同领域的管理权限不能共用一次核验，即使事件已应用也不允许跨空间重放。
            if (!request.spaceId().equals(inspectedSpace)) throw blocked("listingRecoveryPlan");
            var status = action.get();
            if (status.state() == RagIndexState.APPLIED) pending.remove(request.eventId());
            LOG.info("listing-recovery phase=replay state={} keyword={} vector={} pending={}", status.state(),
                    status.keyword().appliedRevision(), status.vector().appliedRevision(), pending.size());
            return status;
        } finally { leave(); }
    }

    IndexDocument checkLocked(LedgerDocument d) {
        requireCurrent();
        var expected = pending.get(d.eventId);
        if (expected == null) throw blocked("listingRecoveryPlan");
        checkRetry(d.keywordError, d.keywordAttempts);
        checkRetry(d.vectorError, d.vectorAttempts);
        try {
            if (!d.spaceId.equals(inspectedSpace)) throw blocked("listingRecoveryPlan");
            var document = audits.get(inspectedSpace).recheckLocked(d, expected, keyword.get(), vector.get());
            requireCurrent();
            return document;
        } catch (RagException failure) { throw failure; }
        catch (RuntimeException failure) { throw blocked("listingRecoveryAudit"); }
    }

    private void checkRetry(RagErrorCode error, int attempts) {
        if (error == null) return;
        if (attempts > RagIndexWorker.MAX_RETRIES || RagIndexWorker.permanent(error)) {
            throw blocked("listingRecoveryStopped");
        }
    }

    synchronized <T> Callable<T> write(Callable<T> operation) {
        long round = generation;
        return () -> {
            synchronized (this) {
                requireCurrent();
                if (!busy || inFlight || generation != round) throw blocked("listingRecoveryBusy");
                inFlight = true;
            }
            writing.set(true);
            try { return operation.call(); }
            finally {
                writing.remove();
                synchronized (this) { inFlight = false; }
            }
        };
    }

    void checkObserved(String eventId, IndexSink.Backend backend, Optional<IndexSink.StoredRevision> stored) {
        requireWrite(inspectedSpace);
        var ticket = pending.get(eventId);
        if (ticket == null || !stored.equals(backend == IndexSink.Backend.KEYWORD ? ticket.keyword() : ticket.vector())) {
            throw blocked("listingChanged");
        }
    }

    public synchronized void requireWrite(String spaceId) {
        if (!busy || !Boolean.TRUE.equals(writing.get()) || !Objects.equals(inspectedSpace, spaceId)) {
            throw blocked("listingRecovery");
        }
        requireCurrent();
    }

    private void requireCurrent() {
        if (Thread.currentThread().isInterrupted() || !clock.instant().isBefore(expires)) {
            throw blocked("listingRecoveryInspect");
        }
    }

    private synchronized void enter() {
        // 取消超时请求并不代表底层调用已退出。旧请求退出前不得继续核验或写入。
        if (busy || inFlight) throw blocked("listingRecoveryBusy");
        busy = true;
        generation++;
    }

    private synchronized void leave() { busy = false; }

    private static RagException blocked(String field) {
        return new RagException(RagErrorCode.SPACE_NOT_READY, field);
    }
}
