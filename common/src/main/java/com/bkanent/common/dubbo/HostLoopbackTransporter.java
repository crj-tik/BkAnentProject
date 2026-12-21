package com.bkanent.common.dubbo;

import org.apache.dubbo.common.URL;
import org.apache.dubbo.remoting.ChannelHandler;
import org.apache.dubbo.remoting.Client;
import org.apache.dubbo.remoting.RemotingException;
import org.apache.dubbo.remoting.RemotingServer;
import org.apache.dubbo.remoting.Transporter;
import org.apache.dubbo.remoting.transport.netty4.NettyClient;

import java.net.InetSocketAddress;

/** 只改变已映射消费者的套接字目标；协议、编解码和连接生命周期仍由 Dubbo 处理。 */
public final class HostLoopbackTransporter implements Transporter {
    @Override
    public RemotingServer bind(URL url, ChannelHandler handler) {
        throw new UnsupportedOperationException("consumer only");
    }

    @Override
    public Client connect(URL url, ChannelHandler handler) throws RemotingException {
        if (!"true".equals(System.getenv("BK_HOST_DUBBO_ENABLED")) || !"127.0.0.1".equals(url.getHost())
                || (url.getPort() != 21881 && url.getPort() != 21898) || url.hasParameter("ipv6")) {
            throw new IllegalArgumentException("invalid host consumer endpoint");
        }
        return new NettyClient(url, handler) {
            @Override public InetSocketAddress getConnectAddress() {
                // Dubbo 默认的 filterLocalHost 会把回环地址替换为网卡 IP，而宿主只允许回环发布。
                return new InetSocketAddress("127.0.0.1", getUrl().getPort());
            }
        };
    }
}
