package com.bkanent.rag.retrieval;

import com.bkanent.common.rag.RagErrorCode;
import com.bkanent.common.rag.RagException;
import com.bkanent.common.rag.RagStage;
import com.bkanent.rag.storage.RagSpaceDefinition.Limits;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/** 一次房源请求共享的单调时钟、候选额度与适配器调用计数。 */
final class RagListingBudget {
    // T05-DEV 两种授权的非阶段耗时 P95 最大 4.096 毫秒。仅作开发预留，LIVE 另行冻结。
    private static final long RETURN_RESERVE = TimeUnit.MILLISECONDS.toNanos(5);
    static final int MAX_ATTEMPTS = 2;
    static final int MAX_BRANCHES = 4;
    record BranchAttempts(int branch, boolean supplement, int keywordLimit, int vectorLimit,
                          int keywordAttempts, int vectorAttempts) { }
    record Stats(int keywordLimit, int vectorLimit, int reservedKeywords, int reservedVectors,
                 int keywordAttempts, int vectorAttempts,
                 int keywordHits, int vectorHits, int ledgerReads, int rerankAttempts, int rerankCount,
                 long recallBytes, long rerankBytes, long queuedNanos, long remainingNanos, int cancelled, int rejected,
                 int branches, int rerankLimit, long recallByteLimit, long rerankByteLimit,
                 long recallWindowNanos, long rerankWindowNanos, long totalWindowNanos, long returnReserveNanos,
                 int firstBranchLimit, int retryLimit, List<BranchAttempts> byBranch) { }

    private final LongSupplier clock;
    private final Limits limits;
    private final long authorization;
    private final long started;
    private final long overall;
    private final long recall;
    private final int keywords;
    private final int vectors;
    private final int rerank;
    private final EnumMap<RagStage, Integer> attempts = new EnumMap<>(RagStage.class);
    private final EnumMap<RagStage, Integer> branchAttempts = new EnumMap<>(RagStage.class);
    private final List<BranchAttempts> completed = new ArrayList<>();
    private int branches;
    private int reservedKeywords;
    private int reservedVectors;
    private int branchKeywords;
    private int branchVectors;
    private boolean pending;
    private boolean supplement;
    private boolean expanded;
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
        this.started = started;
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
    synchronized long recall() {
        return supplement ? supplementDeadline : expanded ? expansionDeadline() : recall;
    }

    private long expansionDeadline() {
        // 初查和补检均须预留重排与返回复验时间。上游时限或授权更短时禁止给分支续期。
        return Math.min(recall, beforeRerank());
    }

    private long beforeRerank() {
        return overall - TimeUnit.MILLISECONDS.toNanos(limits.rerankTimeoutMillis()) - RETURN_RESERVE;
    }

    synchronized long expansionWindow() {
        remaining(recall);
        return Math.max(0, expansionDeadline() - clock.getAsLong());
    }

    synchronized boolean admitExpansion(int count) {
        if (branches != 0 || expanded || count < 3 || count > MAX_BRANCHES
                || expansionWindow() < TimeUnit.MILLISECONDS.toNanos(count)) return false;
        expanded = true;
        return true;
    }

    synchronized long ledgerDeadline() {
        return expanded ? beforeRerank() : overall;
    }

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
        remaining(recall());
        // 前一批双路均返回才可开下一批，未命中也不退回已派发额度。
        if (pending || supplement || branches >= MAX_BRANCHES || attempts.containsKey(RagStage.LEDGER)
                || k < 1 || v < 1 || k > keywords - reservedKeywords
                || v > vectors - reservedVectors) {
            throw new RagException(RagErrorCode.INVALID_ARGUMENT, "recallPlan");
        }
        if (recallBytes >= limits.maxRecallUtf8Bytes()) {
            throw new RagException(RagErrorCode.INVALID_ARGUMENT, "recallTextBudget");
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
        // 补检继续使用初查预留的窗口，不能重新取得完整时限。
        long latest = expansionDeadline();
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
        boolean route = stage == RagStage.KEYWORD || stage == RagStage.VECTOR;
        remaining(route ? Math.min(recall(), deadline) : deadline);
        int used = (route ? branchAttempts : attempts).getOrDefault(stage, 0);
        // 各分支每路和整次重排分别只允许一次瞬时重试，账本不重试。
        if (used >= MAX_ATTEMPTS || (stage == RagStage.LEDGER && (pending || used != (supplement ? 1 : 0)))) {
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
        if (pending) completed.add(currentBranch());
        pending = false;
    }

    private BranchAttempts currentBranch() {
        return new BranchAttempts(branches - 1, supplement, branchKeywords, branchVectors,
                branchAttempts.getOrDefault(RagStage.KEYWORD, 0), branchAttempts.getOrDefault(RagStage.VECTOR, 0));
    }

    synchronized void beforeRead() {
        remaining(ledgerDeadline());
        ledgerReads++;
    }

    synchronized long prepareRerank(int count, long bytes) {
        remaining(overall);
        if (rerankCount != 0 || count < 1 || count > rerank) throw new RagException(RagErrorCode.INVALID_ARGUMENT, "rerankCandidates");
        if (bytes < 0 || bytes > limits.maxRerankUtf8Bytes()) throw new RagException(RagErrorCode.INVALID_ARGUMENT, "rerankTextBudget");
        long deadline = Math.min(expanded ? overall - RETURN_RESERVE : overall,
                end(clock.getAsLong(), limits.rerankTimeoutMillis()));
        remaining(deadline);
        rerankCount = count;
        rerankBytes = bytes;
        return deadline;
    }

    synchronized void stop() { closed = true; }
    synchronized void cancelled() { cancelled++; }
    synchronized void rejected() { rejected++; }

    synchronized Stats stats() {
        // 失败或取消也保留当批已进入适配器的尝试数，不把预扣额度当成实际调用。
        var byBranch = new ArrayList<>(completed);
        if (pending) byBranch.add(currentBranch());
        return new Stats(keywords, vectors, reservedKeywords, reservedVectors, attempts.getOrDefault(RagStage.KEYWORD, 0),
                attempts.getOrDefault(RagStage.VECTOR, 0), keywordHits, vectorHits, ledgerReads,
                attempts.getOrDefault(RagStage.RERANK, 0), rerankCount, recallBytes, rerankBytes, queuedNanos,
                Math.max(0, overall - clock.getAsLong()), cancelled, rejected, branches, rerank,
                limits.maxRecallUtf8Bytes(), limits.maxRerankUtf8Bytes(), Math.max(0, recall() - started),
                TimeUnit.MILLISECONDS.toNanos(limits.rerankTimeoutMillis()), Math.max(0, overall - started),
                expanded ? RETURN_RESERVE : 0, MAX_BRANCHES, MAX_ATTEMPTS - 1, List.copyOf(byBranch));
    }
}
