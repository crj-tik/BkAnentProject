package r01.meter;

import com.sun.jna.Library;
import com.sun.jna.Memory;
import com.sun.jna.Native;

import java.io.IOException;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** 只读当前进程已连接的业务套接字。仅记录连接标识、端口和内核累计量，不取地址或载荷。 */
public final class TcpMeter {
    interface LibC extends Library {
        int getsockopt(int fd, int layer, int key, Memory data, Memory size);
        int getsockname(int fd, Memory addr, Memory size);
        int getpeername(int fd, Memory addr, Memory size);
    }

    private static final LibC LIB = Native.load("c", LibC.class);
    private static final Set<Integer> PORTS = Set.of(443, 3306, 6380, 9200, 19530, 20881, 20884, 20891, 20898);
    private static final int SOL_SOCKET = 1, SO_COOKIE = 57, IPPROTO_TCP = 6, TCP_INFO = 11;

    private static int port(int fd, boolean remote, Memory buf, Memory size) {
        size.setInt(0, 128);
        if ((remote ? LIB.getpeername(fd, buf, size) : LIB.getsockname(fd, buf, size)) != 0) return -1;
        int family = buf.getShort(0);
        if (size.getInt(0) < 4 || family != 2 && family != 10) return -1;
        return Short.toUnsignedInt(Short.reverseBytes(buf.getShort(2)));
    }

    private static long cookie(int fd, Memory buf, Memory size) throws IOException {
        size.setInt(0, 8);
        if (LIB.getsockopt(fd, SOL_SOCKET, SO_COOKIE, buf, size) != 0 || size.getInt(0) != 8)
            throw new IOException("COOKIE");
        return buf.getLong(0);
    }

    record Sample(long socket, int local, int remote, long tx, long rx, long retransBytes,
                  long retransSegments, long outSegments, long inSegments) {
        String line() {
            return socket + " " + local + " " + remote + " " + tx + " " + rx + " " + retransBytes
                    + " " + retransSegments + " " + outSegments + " " + inSegments;
        }
    }

    static List<Sample> sample(int testPort) throws IOException {
        if (!System.getProperty("os.name").equals("Linux") || ByteOrder.nativeOrder() != ByteOrder.LITTLE_ENDIAN
                || !System.getProperty("os.arch").equals("amd64")) throw new IOException("ABI");
        List<Sample> rows = new ArrayList<>();
        try (var files = Files.list(Path.of("/proc/self/fd"));
             Memory buf = new Memory(512); Memory size = new Memory(4)) {
            for (var file : files.toList()) {
                int fd = Integer.parseInt(file.getFileName().toString());
                int peer = port(fd, true, buf, size);
                if (testPort > 0 ? peer != testPort : !PORTS.contains(peer)) continue;
                long id = cookie(fd, buf, size);
                int local = port(fd, false, buf, size);
                size.setInt(0, 512);
                // Linux tcp_info 的 bytes_sent 和 bytes_retrans 分别位于偏移 200 和 208。
                if (local <= 0 || id <= 0 || LIB.getsockopt(fd, IPPROTO_TCP, TCP_INFO, buf, size) != 0
                        || size.getInt(0) < 216) throw new IOException("TCP_INFO");
                var row = new Sample(id, local, peer, buf.getLong(200), buf.getLong(128), buf.getLong(208),
                        Integer.toUnsignedLong(buf.getInt(100)), Integer.toUnsignedLong(buf.getInt(156)),
                        Integer.toUnsignedLong(buf.getInt(152)));
                // 数字描述符可被操作系统复用，同一次采样也要核对连接没有被替换。
                if (cookie(fd, buf, size) != id) throw new IOException("FD_REUSED");
                rows.add(row);
            }
        }
        return rows;
    }

    static void capture(Path path) throws IOException {
        Files.write(path, sample(0).stream().map(Sample::line).sorted().toList(), StandardOpenOption.CREATE_NEW);
    }
}
