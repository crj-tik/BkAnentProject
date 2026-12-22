package com.bkanent.rag.retrieval;

import com.bkanent.common.rag.RagErrorCode;
import com.bkanent.common.rag.RagException;
import com.bkanent.common.rag.RagStage;
import com.bkanent.rag.storage.RagSpaceDefinition.Limits;

import java.util.EnumMap;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/** 一次房源请求共享的单调时钟、候选额度与适配器调用计数。 */
final class RagListingBudget {
    record Stats(int keywordLimit, int vectorLimit, int reservedKeywords, int reservedVectors,
                 int keywordAttempts, int vectorAttempts,
                 int keywordHits, int vectorHits, int ledgerReads, int rerankAttempts, int rerankCount,
                 long recallBytes, long rerankBytes, long queuedNanos, long remainingNanos, int cancelled, int rejected) { }

    private final LongSupplier clock;
    private final Limits limits;
    private final long authorization;
    private final long overall;
    private final long recall;
    private final int keywords;
    private final int vectors;
    private final int rerank;
    private final EnumMap<RagStage, Integer> attempts = new EnumMap<>(RagStage.class);
    private final EnumMap<RagStage, Integer> branchAttempts = new EnumMap<>(RagStage.class);
    private int branches;
    private int reservedKeywords;
    private int reservedVectors;
    private int branchKeywords;
    private int branchVectors;
    private boolean pending;
    private boolean supplement;
    private long supplementDeadline;
    private int keywordHits;
    private int vectorHits;
    private int ledgerReads;
    private int rerankCount;
    private long recallBytes;
    private long rerankBytes;
    private long queuedNanos;
    private int cancelled;
    private int rejected;
    private boolean closed;

    RagListingBudget(LongSupplier clock, Limits limits, long started, long upstream, long authorization,
                     int keywords, int vectors, int rerank) {
        this.clock = clock;
        this.limits = limits;
        this.authorization = authorization;
        // 鉴权、就绪检查和排队都占用同一个窗口，逻辑重试不能重置截止点。
        this.overall = Math.min(Math.min(upstream, authorization), end(started, limits.overallTimeoutMillis()));
        this.recall = Math.min(overall, end(started, limits.recallTimeoutMillis()));
        this.keywords = keywords;
        this.vectors = vectors;
        this.rerank = rerank;
    }

    private static long end(long start, long millis) {
        return start + TimeUnit.MILLISECONDS.toNanos(millis);
    }

    long overall() { return overall; }
    synchronized long recall() { return supplement ? supplementDeadline : recall; }

    synchronized long remaining(long deadline) {
        long now = clock.getAsLong();
        if (now >= authorization) throw new RagException(RagErrorCode.AUTHENTICATION_EXPIRED);
        long remaining = Math.min(overall, deadline) - now;
        if (closed || remaining <= 0 || Thread.currentThread().isInterrupted()) {
            throw new RagException(RagErrorCode.TIMEOUT);
        }
        return remaining;
    }

    synchronized void reserveBranch(int k, int v) {
        remaining(recall);
        // 前一批双路均返回才可开下一批，未命中也不退回已派发额度。
        if (pending || supplement || branches >= 4 || attempts.containsKey(RagStage.LEDGER)
                || k < 1 || v < 1 || k > keywords - reservedKeywords
                || v > vectors - reservedVectors) {
            throw new RagException(RagErrorCode.INVALID_ARGUMENT, "recallPlan");
        }
        debit(k, v);
    }

    enum Admission { RESERVED, CAPACITY, TIME, TEXT }

    synchronized Admission reserveSupplement(int k, int v) {
        remaining(overall);
        // 只有首轮账本已完成且尚未重排的请求可以再开一批，整次只可预扣一次。
        if (supplement || pending || branches < 3 || attempts.getOrDefault(RagStage.LEDGER, 0) != 1
                || rerankCount != 0 || k < 1 || v < 1 || k > keywords - reservedKeywords || v > vectors - reservedVectors) {
            return Admission.CAPACITY;
        }
        if (recallBytes >= limits.maxRecallUtf8Bytes()) return Admission.TEXT;
        // 不续期。给重排保留完整配置窗口，另留一个毫秒计时单位给返回检查。
        long latest = Math.min(recall, overall - TimeUnit.MILLISECONDS.toNanos(limits.rerankTimeoutMillis() + 1));
        if (latest - clock.getAsLong() < TimeUnit.MILLISECONDS.toNanos(1)) return Admission.TIME;
        supplementDeadline = latest;
        supplement = true;
        debit(k, v);
        return Admission.RESERVED;
    }

    private void debit(int k, int v) {
        branches++;
        pending = true;
        branchKeywords = k;
        branchVectors = v;
        reservedKeywords += k;
        reservedVectors += v;
        branchAttempts.clear();
    }

    synchronized void begin(RagStage stage, long deadline, long enqueued) {
        remaining(deadline);
        boolean route = stage == RagStage.KEYWORD || stage == RagStage.VECTOR;
        int used = (route ? branchAttempts : attempts).getOrDefault(stage, 0);
        // 各分支每路和整次重排分别只允许一次瞬时重试，账本不重试。
        if (used >= 2 || (stage == RagStage.LEDGER && (pending || used != (supplement ? 1 : 0)))) {
            throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
        }
        if (used == 0 || stage == RagStage.LEDGER) queuedNanos += Math.max(0, clock.getAsLong() - enqueued);
        if (route) branchAttempts.put(stage, used + 1);
        attempts.merge(stage, 1, Integer::sum);
    }

    synchronized void acceptRecall(int keywordCount, int vectorCount, long bytes) {
        remaining(recall());
        if (keywordCount < 0 || vectorCount < 0 || keywordCount > keywords - keywordHits
                || vectorCount > vectors - vectorHits
                || branches > 0 && (!pending || keywordCount > branchKeywords || vectorCount > branchVectors)) {
            throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE, "recallCount");
        }
        if (bytes < 0 || bytes > limits.maxRecallUtf8Bytes() - recallBytes) {
            throw new RagException(RagErrorCode.INVALID_ARGUMENT, "recallTextBudget");
        }
        keywordHits += keywordCount;
        vectorHits += vectorCount;
        recallBytes += bytes;
        pending = false;
    }

    synchronized void beforeRead() {
        remaining(overall);
        ledgerReads++;
    }

    synchronized long prepareRerank(int count, long bytes) {
        remaining(overall);
        if (rerankCount != 0 || count < 1 || count > rerank) throw new RagException(RagErrorCode.INVALID_ARGUMENT, "rerankCandidates");
        if (bytes > limits.maxRerankUtf8Bytes()) throw new RagException(RagErrorCode.INVALID_ARGUMENT, "rerankTextBudget");
        rerankCount = count;
        rerankBytes = bytes;
        return Math.min(overall, end(clock.getAsLong(), limits.rerankTimeoutMillis()));
    }

    synchronized void stop() { closed = true; }
    synchronized void cancelled() { cancelled++; }
    synchronized void rejected() { rejected++; }

    synchronized Stats stats() {
        return new Stats(keywords, vectors, reservedKeywords, reservedVectors, attempts.getOrDefault(RagStage.KEYWORD, 0),
                attempts.getOrDefault(RagStage.VECTOR, 0), keywordHits, vectorHits, ledgerReads,
                attempts.getOrDefault(RagStage.RERANK, 0), rerankCount, recallBytes, rerankBytes, queuedNanos,
                Math.max(0, overall - clock.getAsLong()), cancelled, rejected);
    }
}
