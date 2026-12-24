package com.bkanent.rag.evaluation;

import com.bkanent.common.rag.RagErrorCode;
import com.bkanent.common.rag.RagException;
import com.bkanent.rag.retrieval.RagRetrievalService;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.test.util.ReflectionTestUtils;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static java.util.concurrent.TimeUnit.*;
import static org.junit.jupiter.api.Assertions.*;

/** 单请求脱敏统计。只以序号关联，不在报告中持有原文、用户、令牌或候选。 */
final class RagLoadTrace {
    private static final ThreadLocal<RagLoadTrace> CURRENT = new ThreadLocal<>();
    private static final ThreadLocal<Long> SQL_START = new ThreadLocal<>();
    final String fault;
    final Map<String, Long> counters = new ConcurrentHashMap<>();
    private final AtomicInteger inFlight = new AtomicInteger();
    private final AtomicInteger peak = new AtomicInteger();
    private final long started = System.nanoTime();
    String outcome = "OK";
    String strategy = "none";

    RagLoadTrace(String fault) {
        this.fault = fault;
        assertNull(CURRENT.get());
        CURRENT.set(this);
    }

    static RagLoadTrace current() {
        return Objects.requireNonNull(CURRENT.get(), "异步任务未关联请求");
    }

    void end() {
        counters.put("totalNs", System.nanoTime() - started);
        CURRENT.remove();
    }

    void add(String key, long value) { counters.merge(key, value, Long::sum); }
    long get(String key) { return counters.getOrDefault(key, 0L); }

    boolean reject(RagException failure) {
        // 保留原版错误码。只有实际从线程池或并发许可拒绝点抛出的错误才计为过载。
        if (failure.code() != RagErrorCode.DEPENDENCY_UNAVAILABLE) return false;
        return Arrays.stream(failure.getStackTrace()).anyMatch(frame ->
                frame.getClassName().endsWith(".RagListingDispatcher") && frame.getMethodName().equals("rejected")
                || frame.getClassName().equals(RagRetrievalService.class.getName()) && frame.getMethodName().equals("submit"));
    }

    void check() {
        assertEquals(0, inFlight.get());
        assertTrue(peak.get() <= 2);
        counters.put("routePeak", (long) peak.get());
        assertTrue(get("es") <= 5 && get("embed") <= 5 && get("milvus") <= get("embed"));
        assertTrue(get("rerank") <= 1 && get("permit") <= 1);
        assertTrue(get("recallBytes") <= 1048576 && get("rerankBytes") <= 524288);
        assertTrue(get("esLimit") <= get("keywordCap") && get("embedLimit") <= get("vectorCap"));
        assertTrue(get("rerankDocs") <= get("rerankCap"));
    }

    long enter(String name, int limit) {
        peak.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
        add(name, 1);
        // 向量故障时同一分支重试，物理调用和字节分别记录，逻辑配额只扣首派。
        if (!fault.equals("vector") || !name.equals("embed") || get(name) == 1) add(name + "Limit", limit);
        return System.nanoTime();
    }

    void leave(String name, long start) {
        add(name + "Ns", System.nanoTime() - start);
        inFlight.decrementAndGet();
    }

    /** 每次实际执行都由本地 H2 独立计数，包括同一条预编译语句的再次执行。 */
    public static final class LedgerStatements implements org.h2.api.DatabaseEventListener {
        @Override public void setProgress(int state, String sql, long current, long max) {
            if (state != STATE_STATEMENT_END || !sql.startsWith("SELECT ")
                    || !sql.contains(" FROM rag_document_state WHERE space_id=? AND document_id")) return;
            var trace = CURRENT.get();
            if (trace != null) trace.add("sql", 1);
        }
    }

    static DataSource measured(DataSource database) {
        return new DelegatingDataSource(database) {
            @Override public Connection getConnection() throws SQLException {
                var trace = current();
                if (SQL_START.get() == null) SQL_START.set(System.nanoTime());
                if (trace.fault.equals("ledger")) throw new SQLException("合成账本故障");
                trace.add("borrows", 1);
                long start = System.nanoTime();
                try {
                    return super.getConnection();
                } finally {
                    trace.add("connectNs", System.nanoTime() - start);
                }
            }
        };
    }

    /** 保持原线程数、队列、拒绝策略与任务对象，取消时 remove 仍能找到原 Future。 */
    static final class Workers extends ThreadPoolExecutor {
        private record Ticket(RagLoadTrace trace, long queued) { }
        private final Map<Runnable, Ticket> pending = new ConcurrentHashMap<>();

        private Workers(ThreadPoolExecutor pool) {
            super(pool.getCorePoolSize(), pool.getMaximumPoolSize(), pool.getKeepAliveTime(NANOSECONDS),
                    NANOSECONDS, pool.getQueue(), pool.getThreadFactory(), pool.getRejectedExecutionHandler());
            assertEquals(0, pool.getTaskCount());
            pool.shutdown();
        }

        static Workers install(RagRetrievalService service, boolean enhanced) {
            var original = (ThreadPoolExecutor) ReflectionTestUtils.getField(service, "workers");
            var pool = new Workers(Objects.requireNonNull(original));
            ReflectionTestUtils.setField(service, "workers", pool);
            if (enhanced) {
                var dispatcher = ReflectionTestUtils.getField(service, "dispatcher");
                ReflectionTestUtils.setField(Objects.requireNonNull(dispatcher), "workers", pool);
            }
            return pool;
        }

        @Override public void execute(Runnable job) {
            var trace = current();
            pending.put(job, new Ticket(trace, System.nanoTime()));
            try {
                super.execute(job);
            } catch (RejectedExecutionException full) {
                pending.remove(job);
                throw full;
            }
        }

        @Override public boolean remove(Runnable job) {
            if (!super.remove(job)) return false;
            var ticket = pending.remove(job);
            ticket.trace().add("cancelled", 1);
            return true;
        }

        @Override protected void beforeExecute(Thread thread, Runnable job) {
            var ticket = pending.get(job);
            var trace = ticket.trace();
            CURRENT.set(trace);
            long now = System.nanoTime();
            trace.add("queueNs", now - ticket.queued());
        }

        @Override protected void afterExecute(Runnable job, Throwable failure) {
            try {
                var trace = current();
                if (SQL_START.get() != null) trace.add("ledgerNs", System.nanoTime() - SQL_START.get());
                if (job instanceof Future<?> future && future.isCancelled()) trace.add("cancelled", 1);
            } finally {
                CURRENT.remove();
                SQL_START.remove();
                pending.remove(job);
            }
        }

        void drain() throws InterruptedException {
            long deadline = System.nanoTime() + SECONDS.toNanos(5);
            while (!pending.isEmpty() && System.nanoTime() < deadline) MILLISECONDS.sleep(1);
            assertTrue(pending.isEmpty(), "迟到任务仍占用工作线程");
            assertTrue(getQueue().isEmpty(), "取消后仍有排队任务");
        }
    }
}
