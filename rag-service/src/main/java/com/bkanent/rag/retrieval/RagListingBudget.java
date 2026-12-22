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
    record Stats(int keywordLimit, int vectorLimit, int keywordAttempts, int vectorAttempts,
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
    long recall() { return recall; }

    synchronized long remaining(long deadline) {
        long now = clock.getAsLong();
        if (now >= authorization) throw new RagException(RagErrorCode.AUTHENTICATION_EXPIRED);
        long remaining = Math.min(overall, deadline) - now;
        if (closed || remaining <= 0 || Thread.currentThread().isInterrupted()) {
            throw new RagException(RagErrorCode.TIMEOUT);
        }
        return remaining;
    }

    synchronized void begin(RagStage stage, long deadline, long enqueued) {
        remaining(deadline);
        int used = attempts.getOrDefault(stage, 0);
        // 固定原句计划每路一次逻辑调用，瞬时依赖故障仅可再试一次，账本不重试。
        if (used >= (stage == RagStage.LEDGER ? 1 : 2)) throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
        if (used == 0) queuedNanos += Math.max(0, clock.getAsLong() - enqueued);
        attempts.put(stage, used + 1);
    }

    synchronized void acceptRecall(int keywordCount, int vectorCount, long bytes) {
        remaining(recall);
        keywordHits = keywordCount;
        vectorHits = vectorCount;
        recallBytes = bytes;
        if (keywordCount > keywords || vectorCount > vectors) {
            throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE, "recallCount");
        }
        if (bytes > limits.maxRecallUtf8Bytes()) throw new RagException(RagErrorCode.INVALID_ARGUMENT, "recallTextBudget");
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
        return new Stats(keywords, vectors, attempts.getOrDefault(RagStage.KEYWORD, 0),
                attempts.getOrDefault(RagStage.VECTOR, 0), keywordHits, vectorHits, ledgerReads,
                attempts.getOrDefault(RagStage.RERANK, 0), rerankCount, recallBytes, rerankBytes, queuedNanos,
                Math.max(0, overall - clock.getAsLong()), cancelled, rejected);
    }
}
