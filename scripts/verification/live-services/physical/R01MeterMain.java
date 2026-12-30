package verify;

import com.bkanent.rag.RagApplication;
import org.springframework.boot.builder.SpringApplicationBuilder;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.ServerSocketChannel;
import java.nio.file.Files;
import java.time.Instant;
import static java.nio.charset.StandardCharsets.UTF_8;
import static verify.R01Live.*;

/** 限本轮计量，启动只读且关闭外发。先持久占用窗口，异常退出也不能再打开。 */
public final class R01MeterMain {
    public static void main(String[] args) throws Exception {
        fixtures();
        input("prior").fields().forEachRemaining(e -> SEEN.put(e.getKey(), e.getValue().asText()));
        app = new SpringApplicationBuilder(RagApplication.class, R01Live.class).run(args);
        // 就绪刷新即使在纯关键词查询也会调用固定双模型探针。先核实实际受保护的构造器。
        check(app.containsBean("outbound"));
        app.getBean("ragProtectedRestClientBuilder", org.springframework.web.client.RestClient.Builder.class)
                .requestInterceptors(list -> {
                    // 方法引用由匿名后处理器创建，类名包含外部类和内部类序号。
                    long count = list.stream().filter(x -> x.getClass().isSynthetic()
                            && x.getClass().getName().startsWith("verify.R01Live$")).count();
                    if (count != 1) throw new IllegalStateException("METER_INTERCEPTORS_" + count);
                });
        log("READY " + System.getenv("T05_LEDGER_SEAL"));
        try (var server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
            server.bind(UnixDomainSocketAddress.of("read.sock"));
            while (server.isOpen()) {
                try (var socket = server.accept()) {
                    try {
                        String action = new String(Channels.newInputStream(socket).readNBytes(32), UTF_8);
                        if ("OPEN".equals(action)) {
                            window();
                            check(Instant.parse("2026-12-30T14:24:00Z").getEpochSecond()
                                    == Long.parseLong(System.getenv("T05_DEADLINE")));
                            Files.createFile(LOG.resolve("opened"));
                            perform("PROBE");
                            synchronized (R01Live.class) {
                                // 预扣六次，另有六次已关联探针。续测进程最多 48 次，含四次固定探针。
                                used += 1300 - 48;
                                phase = "SEARCH";
                                log("SEARCH_LIMIT 44");
                            }
                        } else {
                            check("CLOSE".equals(action));
                            synchronized (R01Live.class) {
                                phase = "CLOSED";
                                stopped = true;
                                log("CLOSED");
                            }
                        }
                        Channels.newOutputStream(socket).write("OK".getBytes(UTF_8));
                    } catch (Exception e) {
                        stopped = true;
                        log("BLOCKED " + e.getClass().getSimpleName());
                        Channels.newOutputStream(socket).write("BLOCKED".getBytes(UTF_8));
                    }
                } catch (java.io.IOException e) { stopped = true; }
            }
        }
    }
}
