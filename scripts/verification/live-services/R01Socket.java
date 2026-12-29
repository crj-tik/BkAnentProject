import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.SocketChannel;

/** 客户端只走工作台内的匿名输入和受限进程目录，不将令牌放入参数或文件。 */
public class R01Socket {
    public static void main(String[] args) throws Exception {
        try (var channel = SocketChannel.open(StandardProtocolFamily.UNIX)) {
            channel.connect(UnixDomainSocketAddress.of("read.sock"));
            System.in.transferTo(Channels.newOutputStream(channel));
            channel.shutdownOutput();
            Channels.newInputStream(channel).transferTo(System.out);
        }
    }
}
