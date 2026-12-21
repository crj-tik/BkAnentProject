package com.bkanent.common.dubbo;

import org.apache.dubbo.common.URL;
import org.apache.dubbo.common.extension.Activate;
import org.apache.dubbo.common.url.component.ServiceAddressURL;
import org.apache.dubbo.registry.AddressListener;
import org.apache.dubbo.rpc.cluster.Directory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;

/** 仅在显式启用的宿主 JVM 中，转换 Dubbo 接口目录已经选中的提供者地址。 */
@Activate
public final class HostLoopbackAddressListener implements AddressListener {
    private record Ports(int rpc, int published) { }
    private static final Map<String, Ports> PORTS = Map.of(
            "auth-service", new Ports(20881, 21881), "rag-service", new Ports(20898, 21898));

    @Override
    public List<URL> notify(List<URL> providers, URL consumer, Directory directory) {
        if (!"true".equals(System.getenv("BK_HOST_DUBBO_ENABLED"))) return providers;
        Properties identities = new Properties();
        String file = System.getenv("BK_HOST_DUBBO_MAP");
        if (file != null) {
            try (var reader = Files.newBufferedReader(Path.of(file))) {
                identities.load(reader);
            } catch (IOException | IllegalArgumentException failure) {
                // 映射缺失或损坏不能沿用上一次通知保存的地址。
                identities.clear();
            }
        }
        return translate(providers, consumer, identities);
    }

    static List<URL> translate(List<URL> providers, URL consumer, Properties identities) {
        List<URL> result = new ArrayList<>();
        for (URL provider : providers) {
            // Nacos 的组合 URL 还包含消费者参数，身份只认原始提供者元数据。
            if (!(provider instanceof ServiceAddressURL discovered) || !"dubbo".equals(provider.getProtocol())) continue;
            var advertised = discovered.getUrlParam();
            String application = advertised.getParameter("application");
            String service = consumer.getServiceInterface();
            String timestamp = identities.getProperty(application + "." + service);
            Ports ports = application == null ? null : PORTS.get(application);
            if (ports == null || ports.rpc != provider.getPort()
                    || !provider.getHost().equals(identities.getProperty(application))
                    || timestamp == null || !timestamp.equals(advertised.getParameter("timestamp"))
                    || !"provider".equals(advertised.getParameter("side"))
                    || !"providers".equals(advertised.getParameter("category"))
                    || !service.equals(advertised.getParameter("interface")) || !service.equals(provider.getPath())) continue;
            result.add(provider.setHost("127.0.0.1").setPort(ports.published)
                    .removeParameter("ipv6").addParameter("client", "bk-host-loopback"));
        }
        // RegistryDirectory 对普通空列表会复用旧 invoker，只有 empty 协议会销毁旧连接。
        return result.isEmpty() ? List.of(consumer.setProtocol("empty")) : result;
    }
}
