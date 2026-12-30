package verify;

import com.bkanent.rag.RagApplication;
import org.springframework.boot.builder.SpringApplicationBuilder;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.ServerSocketChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import static java.nio.charset.StandardCharsets.UTF_8;
import static verify.R01Live.*;

/** 重启默认封闭。单次开启只允许固定探针和已校验房源检索，无装载命令。 */
public class R01Resume {
    public static void main(String[] args) throws Exception {
        fixtures();
        input("prior").fields().forEachRemaining(e -> SEEN.put(e.getKey(), e.getValue().asText()));
        app = new SpringApplicationBuilder(RagApplication.class, R01Live.class).run(args);
        log("READY " + System.getenv("T05_LEDGER_SEAL"));
        try (var server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
            server.bind(UnixDomainSocketAddress.of("read.sock"));
            while (server.isOpen()) {
                try (var socket = server.accept()) {
                    String action = new String(Channels.newInputStream(socket).readNBytes(32), UTF_8);
                    try {
                        if ("OPEN".equals(action)) {
                            // 持久独占标记在第一笔外发前落盘，进程重启也不能重置本轮额度。
                            window();
                            Files.createFile(LOG.resolve("opened"));
                            perform("PROBE");
                            synchronized (R01Live.class) {
                                used += 1300 - 16;
                                phase = "SEARCH";
                                log("SEARCH_LIMIT 12");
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
