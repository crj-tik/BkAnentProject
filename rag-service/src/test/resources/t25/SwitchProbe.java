package com.bkanent.rag.evaluation;

import com.bkanent.common.rag.*;
import com.bkanent.rag.index.RagIndexWorker;
import com.bkanent.rag.retrieval.RagRetrievalService;
import org.springframework.core.io.ClassPathResource;

import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;

import static com.bkanent.rag.evaluation.RagDataset.*;
import static org.junit.jupiter.api.Assertions.*;

/** T25 分三个 JVM 接力。只切换本进程内的测试入口，不启动服务注册或管理端口。 */
public final class SwitchProbe {
    private final RagReplayFixture fixture;
    private final IndexContinuity index;
    private final Path template;
    private final RagSearchRequest sample;
    private final Map<String, Object> result = new LinkedHashMap<>();

    private SwitchProbe(RagReplayFixture fixture, IndexContinuity index, Path template, RagSearchRequest sample) {
        this.fixture = fixture;
        this.index = index;
        this.template = template;
        this.sample = sample;
    }

    private LocalInstance start(boolean enhanced) throws Exception {
        return new LocalInstance(fixture, index, sample, template, enhanced);
    }

    private void toggle() throws Exception {
        try (var initial = start(false); var pilot = start(true); var closed = start(false)) {
            var active = new AtomicReference<>(initial);
            initial.checkSwitch(false);
            result.put("initial", active.get().dualAuth());
            index.submit(initial.client(false), 1);
            index.apply();
            result.put("insert", index.observe(initial.client(true), 1, 1));
            pilot.checkSwitch(false);
            assertTrue(active.compareAndSet(initial, pilot));
            initial.stop();
            assertTrue(initial.workers.awaitTermination(5, TimeUnit.SECONDS));
            result.put("enabled", active.get().dualAuth());
            index.submit(pilot.client(true), 2);
            result.put("pendingUpdate", index.observe(pilot.client(false), 2, 1));
            closed.checkSwitch(false);
            drain(active, pilot, closed);
            result.put("beforeRollback", index.observe(closed.client(true), 2, 1));
        }
    }

    private void drain(AtomicReference<LocalInstance> active, LocalInstance pilot, LocalInstance closed) throws Exception {
        var slow = new LocalInstance.DelayedBackend();
        pilot.pending = slow;
        int ranks = pilot.ranks();
        int capacity = pilot.workers.getMaximumPoolSize() - 1;
        var callers = Executors.newSingleThreadExecutor();
        try {
            var request = callers.submit(() -> active.get().search(true));
            assertTrue(slow.entered.await(5, TimeUnit.SECONDS));
            // 请求已经派发，关闭入口只影响后续请求，不能把在途请求重新送到新实例。
            assertFalse(request.isDone());
            assertTrue(active.compareAndSet(pilot, closed));
            result.put("disabled", active.get().dualAuth());
            assertEquals(1, slow.exited.getCount());
            var failure = assertThrows(ExecutionException.class, () -> request.get(12, TimeUnit.SECONDS));
            var error = assertInstanceOf(RagException.class, failure.getCause());
            assertEquals(RagErrorCode.TIMEOUT, error.code());
            assertTrue(slow.interrupted.await(2, TimeUnit.SECONDS));
            pilot.stop();
            assertTrue(pilot.workers.isShutdown());
            assertFalse(pilot.workers.isTerminated());
            assertTrue(pilot.slots.availablePermits() < capacity);
            slow.release.countDown();
            assertTrue(slow.exited.await(3, TimeUnit.SECONDS));
            assertTrue(pilot.workers.awaitTermination(5, TimeUnit.SECONDS));
            assertTrue(pilot.workers.getQueue().isEmpty());
            assertEquals(capacity, pilot.slots.availablePermits());
            assertEquals(ranks, pilot.ranks());
            assertSame(closed, active.get());
            result.put("drain", Map.of("error", error.code(), "cancelObserved", true, "pendingAtStop", true,
                    "terminated", pilot.workers.isTerminated(), "queued", pilot.workers.getQueue().size(),
                    "lateReranks", pilot.ranks() - ranks, "returnedSlots", pilot.slots.availablePermits()));
        } finally {
            slow.release.countDown();
            callers.shutdownNow();
            assertTrue(callers.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    private void resume(boolean original) throws Exception {
        try (var instance = start(false)) {
            instance.checkSwitch(original);
            int revision = original ? 2 : 3;
            result.put("received", index.observe(instance.client(false), revision, revision - 1));
            index.apply();
            result.put("applied", index.observe(instance.client(true), revision, revision));
            result.put("closed", instance.dualAuth());
            if (original) {
                index.submit(instance.client(false), 3);
                result.put("pendingDelete", index.observe(instance.client(true), 3, 2));
            } else {
                // 已应用的删除再次交给工作器不能重写、丢失或复活。
                index.apply();
                assertEquals(result.get("applied"), index.observe(instance.client(false), 3, 3));
            }
        }
    }

    public static void main(String[] args) throws Exception {
        Path classes = Path.of(args[0]).toRealPath(), backup = Path.of(args[2]), root = Path.of(args[3]);
        for (var type : List.of(RagRetrievalService.class, RagIndexWorker.class)) {
            assertEquals(classes, Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toRealPath());
        }
        assertEquals(classes.resolve("application.yml"), Path.of(new ClassPathResource("application.yml").getURI()).toRealPath());
        var stage = args[1];
        assertTrue(Set.of("switch", "rollback", "restore").contains(stage));
        boolean first = stage.equals("switch");
        Path dev = root.resolve("dev-only");
        if (first) RagDataset.main(new String[]{dev.toString(), "dev"});
        var sample = Arrays.stream(JSON.readValue(dev.resolve("dev/queries.json").toFile(), Query[].class))
                .map(Query::request).filter(q -> q.requestId().equals("dev-same-11")).findFirst().orElseThrow();
        Map<String, Object> result;
        try (var fixture = new RagReplayFixture(dev);
             var index = new IndexContinuity(root, first, backup.resolve("A-watermarks.json"))) {
            var probe = new SwitchProbe(fixture, index, backup.resolve("rag-service.yaml"), sample);
            if (first) probe.toggle();
            else probe.resume(stage.equals("rollback"));
            result = probe.result;
            result.put("stage", stage);
            result.put("watermarks", index.watermarks());
            result.put("dev", digest(dev.resolve("dev/manifest.json")));
        }
        JSON.writeValue(root.resolve(stage + ".json").toFile(), result);
    }
}
