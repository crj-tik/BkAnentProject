package r01.meter;

import java.io.*;
import java.net.InetSocketAddress;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordingFile;

/** 串行专用窗口。只写数值、端口、固定操作名和随机关联号，不采集 SQL、头部、正文或凭据。 */
public final class Probe {
    static final Set<String> hooks = ConcurrentHashMap.newKeySet();
    static final Queue<String> errors = new ConcurrentLinkedQueue<>();
    static final ThreadLocal<Deque<Span>> local = ThreadLocal.withInitial(ArrayDeque::new);
    static volatile Window current;
    private static final boolean TRANSPORT = Boolean.getBoolean("r01.transport");
    private static final AtomicInteger dispatches = new AtomicInteger();
    private static final Map<Long,String> faults = new ConcurrentHashMap<>();
    private static volatile boolean modelProcess;
    static final String OFF = "-";
    static final int MAX = 80000;

    static final class Window {
        final String id;
        final Queue<String> rows = new ConcurrentLinkedQueue<>();
        final AtomicInteger count = new AtomicInteger();
        final AtomicInteger faultCount = new AtomicInteger();
        final long from = epoch(Instant.now());
        long to;
        Window(String id) { this.id = id; }
        void write(String op, long thread, long at, long ns, long value, long key, int flag) {
            int n = count.incrementAndGet();
            if (n > MAX) { if (n == MAX+1) bad("OVERFLOW"); return; }
            rows.add(op + " " + thread + " " + at + " " + ns + " " + value + " " + key + " " + flag);
        }
    }

    record Span(Window window, String op, long at, long value) {}
    private static long epoch(Instant t) { return t.getEpochSecond() * 1000000000L + t.getNano(); }
    public static void hooked(String op) { hooks.add(op); }
    public static void bad(String reason) { errors.add(reason); }
    public static void enter(String op, long arg) {
        Window w = current;
        if (w != null) local.get().push(new Span(w, op, System.nanoTime(), arg));
    }
    public static void exit(String op, boolean failed) {
        var stack = local.get();
        if (stack.isEmpty()) return;
        Span span = stack.peek();
        if (!span.op.equals(op) && !((op.equals("WORK") || op.equals("QUEUED")) && span.op.startsWith(op + "_"))) return;
        stack.pop();
        if (current != span.window) { bad("CROSSED_WINDOW"); return; }
        span.window.write(span.op, Thread.currentThread().getId(), span.at, System.nanoTime() - span.at,
                span.value, 0, failed ? 1 : 0);
    }
    public static void tick(String op) {
        Window w = current;
        if (w != null) w.write(op, Thread.currentThread().getId(), System.nanoTime(), 0, 0, 0, 0);
    }

    /** 在实际 HTTP 执行端二次核对。缺少计量窗口或原发送拦截器时，连固定就绪探针也不得出站。 */
    public static void requireGuard() {
        if (!modelProcess) return;
        boolean protectedTransport = false, intercepted = false;
        for (var frame : Thread.currentThread().getStackTrace()) {
            if (frame.getClassName().startsWith("com.bkanent.rag.security.http.RagProtectedRequestFactory")) protectedTransport = true;
            if (frame.getClassName().equals("verify.R01Live") && frame.getMethodName().equals("send")) intercepted = true;
        }
        if (protectedTransport && (!intercepted || current == null)) {
            bad("MISSING_GUARD");
            throw new IllegalStateException("MISSING_GUARD");
        }
        if (intercepted) {
            if (TRANSPORT && (current == null || dispatches.incrementAndGet() > 48)) {
                bad("CAP");
                throw new IllegalStateException("CAP");
            }
            tick("GUARDED_HTTP");
        }
    }
    public static void stage(String op, Enum<?> stage, long deadline) {
        if (current == null) return;
        if (TRANSPORT && op.equals("QUEUED") && stage.name().equals("KEYWORD")) {
            local.get().stream().filter(s -> s.op.equals("RAG_RPC") && s.value > 0).findFirst()
                    .ifPresent(s -> faults.put(deadline, switch ((int)s.value) {
                        case 1 -> "FIRST";
                        case 2 -> "ALWAYS";
                        case 3 -> "TIMEOUT";
                        default -> throw new IllegalStateException("FAULT");
                    }));
        }
        enter(op + "_" + stage.name(), deadline);
    }

    public static void request(Object request) {
        Window w = current;
        if (!TRANSPORT || w == null || request == null) { enter("RAG_RPC", 0); return; }
        long code = 0;
        try {
            UUID id = UUID.fromString((String)request.getClass().getMethod("requestId").invoke(request));
            w.write("RAG_ID", Thread.currentThread().getId(), System.nanoTime(), 0, id.getMostSignificantBits(),
                    id.getLeastSignificantBits(), 0);
            // 受管窗口 ID 必须与本轮 Listing 专用签名请求完全一致，其他流量不能进入故障分支。
            if (id.toString().equals(w.id)) {
                Path marker = Path.of("/run/r01-meter", w.id + ".case");
                if (Files.exists(marker)) code = switch (Files.readString(marker)) {
                    case "FIRST" -> 1;
                    case "ALWAYS" -> 2;
                    case "TIMEOUT" -> 3;
                    default -> throw new IOException("CASE");
                };
            }
        } catch (Exception failure) { bad("CORRELATION"); }
        enter("RAG_RPC", code);
    }

    /** 模拟收到真实搜索结果后丢失应答，不停 ES，不改查询和重试策略。 */
    public static void received(List<?> hits, String op) throws IOException {
        Window w = current;
        if (!TRANSPORT || w == null) return;
        w.write(op + "_RESULT", Thread.currentThread().getId(), System.nanoTime(), 0, hits.size(), 0, 0);
        if (!op.equals("ES_SEARCH")) return;
        Span worker = local.get().stream().filter(s -> s.op.equals("WORK_KEYWORD")).findFirst().orElse(null);
        if (worker == null) return;
        String mode = faults.get(worker.value);
        if (mode == null || mode.equals("FIRST") && w.faultCount.getAndIncrement() != 0) return;
        tick("FAULT_" + mode);
        if (mode.equals("TIMEOUT")) {
            try {
                TimeUnit.NANOSECONDS.sleep(Math.max(1, worker.value - System.nanoTime()) + 500_000_000L);
            } catch (InterruptedException interrupted) {
                tick("CANCELLED");
                Thread.currentThread().interrupt();
            }
        }
        throw new IOException("R01_SYNTHETIC_REPLY_LOSS");
    }

    // 在调用所在端口对内，按请求号配对编码、请求解码、响应解码。过滤心跳及单向事件。
    static long ports(InetSocketAddress a, InetSocketAddress b) {
        return ((long)Math.min(a.getPort(), b.getPort()) << 16) | Math.max(a.getPort(), b.getPort());
    }
    public static void send(long id, boolean event, InetSocketAddress a, InetSocketAddress b) {
        Window w = current;
        if (w == null || event) return;
        if (a == null || b == null) { bad("PORT"); return; }
        w.write("REQUEST", Thread.currentThread().getId(), System.nanoTime(), 0, ports(a,b), id, 0);
    }
    public static void frame(byte[] header, InetSocketAddress a, InetSocketAddress b) {
        Window w = current;
        if (w == null) return;
        if (a == null || b == null || header == null || header.length < 16) { bad("FRAME"); return; }
        if ((header[2] & 0x20) != 0) return;
        var frame = java.nio.ByteBuffer.wrap(header);
        int len = frame.getInt(12);
        if (len < 0 || len > Integer.MAX_VALUE-16) { bad("FRAME_LENGTH"); return; }
        w.write((header[2] & 0x80) != 0 ? "REQUEST_IN" : "RESPONSE_IN", Thread.currentThread().getId(),
                System.nanoTime(), 0, ports(a,b), frame.getLong(4), 16 + len);
    }

    public static void boot(String role) throws Exception {
        modelProcess = role.equals("rag-service");
        if (!Set.of("agent-service","listing-master-service","rag-service","memory-service","auth-service","gateway","test")
                .contains(role)) throw new IllegalArgumentException("ROLE");
        Path root = Path.of(System.getProperty("r01.meter.dir", "/run/r01-meter"));
        Thread observer = new Thread(() -> {
            try {
                while (!Files.exists(root.resolve("start"))) Thread.sleep(100);
                collect(root, role);
            } catch (Throwable e) {
                current = null;
                try { Files.writeString(root.resolve(role + ".failed"), e.getClass().getSimpleName()
                        + " " + e.getStackTrace()[0].getLineNumber()); }
                catch (IOException ignored) { System.err.println("METER_FAILED"); }
            }
        }, "r01-meter");
        observer.setDaemon(true);
        observer.start();
    }

    static void collect(Path root, String role) throws Exception {
        List<Window> done = new ArrayList<>();
        int sequence = 0;
        try (var rec = new Recording()) {
            rec.enable("jdk.SocketRead").withoutStackTrace().withThreshold(Duration.ZERO);
            rec.enable("jdk.SocketWrite").withoutStackTrace().withThreshold(Duration.ZERO);
            rec.enable("jdk.DataLoss").withoutStackTrace();
            rec.start();
            Files.createFile(root.resolve(role + ".armed"));
            long end = System.nanoTime() + Duration.ofMinutes(15).toNanos();
            while (System.nanoTime() < end && !Files.exists(root.resolve("finish"))) {
                // 每个序号只发布一次，避免 Windows 与容器同时打开同一文件时覆盖失败。
                Path signal = root.resolve("signal-" + sequence);
                if (Files.exists(signal)) {
                    String id = Files.readString(signal).strip();
                    sequence++;
                    if (id.equals(OFF) && current != null) {
                        Window old = current;
                        current = null;
                        old.to = epoch(Instant.now());
                        if (TRANSPORT) {
                            TcpMeter.capture(root.resolve(role + "." + old.id + ".after"));
                            faults.clear();
                        }
                        done.add(old);
                        Files.writeString(root.resolve(role + "." + old.id + ".count"), String.valueOf(old.count.get()),
                                StandardOpenOption.CREATE_NEW);
                        Files.createFile(root.resolve(role + "." + old.id + ".off"));
                    } else if (!id.equals(OFF) && current == null) {
                        if (!UUID.fromString(id).toString().equals(id) || done.size() >= 60) throw new IOException("SCOPE");
                        if (TRANSPORT) TcpMeter.capture(root.resolve(role + "." + id + ".before"));
                        current = new Window(id);
                        Files.createFile(root.resolve(role + "." + id + ".on"));
                    } else throw new IOException("ORDER");
                }
                Thread.sleep(30);
            }
            if (current != null || !Files.exists(root.resolve("finish"))) throw new IOException("TIMEOUT");
            rec.stop();
            Path trace = Files.createTempFile("r01-socket-", ".jfr");
            try {
                rec.dump(trace);
                sockets(done, trace);
            } finally { Files.deleteIfExists(trace); }
        }
        for (Window window : done) Files.write(root.resolve(role + "." + window.id + ".tsv"), window.rows,
                StandardOpenOption.CREATE_NEW);
        Files.write(root.resolve(role + ".hooks"), new TreeSet<>(hooks), StandardOpenOption.CREATE_NEW);
        if (!errors.isEmpty()) Files.write(root.resolve(role + ".failed"), errors, StandardOpenOption.CREATE_NEW);
        Files.createFile(root.resolve(role + ".done"));
    }

    static void sockets(List<Window> windows, Path path) throws IOException {
        try (RecordingFile file = new RecordingFile(path)) {
            while (file.hasMoreEvents()) {
                var event = file.readEvent();
                String kind = event.getEventType().getName();
                if (kind.equals("jdk.DataLoss")) bad("JFR_LOSS");
                boolean rx = kind.equals("jdk.SocketRead");
                if (!rx && !kind.equals("jdk.SocketWrite")) continue;
                long at = epoch(event.getEndTime());
                int port = event.getInt("port");
                long bytes = event.getLong(rx ? "bytesRead" : "bytesWritten");
                if (bytes <= 0 || port < 0) continue;
                for (Window window : windows) {
                    if (window.from <= at && at <= window.to) {
                        window.write(rx ? "RX" : "TX", event.getThread().getJavaThreadId(), at,
                                event.getDuration().toNanos(), bytes, port, 0);
                    }
                }
            }
        }
    }
}
