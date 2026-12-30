package r01.meter;

import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.util.List;

/** 独立验证计数边界，不连接真实进程。 */
public final class ProbeTest {
    enum Stage { KEYWORD }
    public static void main(String[] args) {
        var a = new InetSocketAddress(20898);
        var b = new InetSocketAddress(42101);
        if (Probe.ports(a, b) != Probe.ports(b, a)) throw new AssertionError();
        byte[] header = new byte[16];
        header[2] = (byte)0x80;
        ByteBuffer.wrap(header).putLong(4, 90).putInt(12, 300);
        var current = new Probe.Window("test");
        Probe.current = current;
        Probe.send(90, false, a, b);
        Probe.frame(header, b, a);
        header[2] = 0;
        Probe.frame(header, a, b);
        header[2] = 32;
        Probe.frame(header, a, b);
        Probe.send(91, true, b, a);
        Probe.stage("WORK", Stage.KEYWORD, 100);
        Probe.enter("SQL", 0);
        Probe.tick("APP_ATTEMPT");
        Probe.exit("SQL", true);
        Probe.exit("WORK", false);
        Probe.current = null;
        Probe.tick("OUTSIDE");
        var keys = current.rows.stream().map(x -> x.split(" ")[0]).toList();
        if (!keys.equals(List.of("REQUEST", "REQUEST_IN", "RESPONSE_IN", "APP_ATTEMPT", "SQL", "WORK_KEYWORD"))
                || current.rows.stream().filter(x -> x.endsWith(" 90 316")).count() != 2
                || current.rows.stream().noneMatch(x -> x.startsWith("SQL ") && x.endsWith(" 1"))
                || !Probe.local.get().isEmpty() || !Probe.errors.isEmpty()) throw new AssertionError();
    }
}
