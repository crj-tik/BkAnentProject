package r01.meter;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.List;

/** 两条回环连接共用监听端口，用不同的双向长度验证内核字段和连接归属。 */
public final class TcpMeterTest {
    public static void main(String[] args) throws Exception {
        var local = InetAddress.getLoopbackAddress();
        try (var server = new ServerSocket(0, 2, local);
             var a = new Socket(local, server.getLocalPort()); var pa = server.accept();
             var b = new Socket(local, server.getLocalPort()); var pb = server.accept()) {
            int port = server.getLocalPort();
            var before = TcpMeter.sample(port);
            exchange(a, pa, 83);
            exchange(pa, a, 191);
            exchange(b, pb, 401);
            exchange(pb, b, 601);
            var after = TcpMeter.sample(port);
            if (before.size() != 2 || after.size() != 2 || before.get(0).socket() == before.get(1).socket())
                throw new AssertionError("COUNT");
            verify(before, after, a, 83, 191);
            verify(before, after, b, 401, 601);
            System.out.println("TCP_INFO OK");
        }
    }
    private static void exchange(Socket sender, Socket peer, int size) throws Exception {
        peer.setSoTimeout(2000);
        sender.getOutputStream().write(new byte[size]);
        if (peer.getInputStream().readNBytes(size).length != size) throw new AssertionError("READ");
    }
    private static void verify(List<TcpMeter.Sample> before, List<TcpMeter.Sample> after, Socket socket, int tx, int rx) {
        var a = before.stream().filter(v -> v.local() == socket.getLocalPort()).findFirst().orElseThrow();
        var b = after.stream().filter(v -> v.socket() == a.socket()).findFirst().orElseThrow();
        if (b.tx() - a.tx() != tx || b.rx() - a.rx() != rx || b.retransBytes() != a.retransBytes()
                || b.outSegments() <= a.outSegments() || b.inSegments() <= a.inSegments()) throw new AssertionError("TCP");
    }
}
