package com.bkanent.common.dubbo;

import org.apache.dubbo.common.URL;
import org.apache.dubbo.common.url.component.DubboServiceAddressURL;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;

class HostLoopbackAddressListenerTest {
    private static final String TYPE = "com.bkanent.common.rpc.RagPrincipalRpcService";
    private final URL consumer = URL.valueOf("consumer://localhost/" + TYPE + "?application=host&side=consumer");
    private final String provider = "dubbo://172.24.0.10:20881/" + TYPE + "?application=auth-service&side=provider"
            + "&category=providers&interface=" + TYPE + "&timestamp=100&serialization=fastjson2ctor";
    private final Properties map = new Properties();

    HostLoopbackAddressListenerTest() {
        map.setProperty("auth-service", "172.24.0.10");
        map.setProperty("auth-service." + TYPE, "100");
    }

    @Test void onlyRewritesTransportOfCurrentDiscoveredInstance() {
        URL url = discovered(provider);
        URL result = HostLoopbackAddressListener.translate(List.of(url), consumer, map).get(0);
        assertThat(result.getAddress()).isEqualTo("127.0.0.1:21881");
        assertThat(result.getPath()).isEqualTo(TYPE);
        assertThat(result.getParameter("client")).isEqualTo("bk-host-loopback");
        assertThat(result.getParameter("serialization")).isEqualTo("fastjson2ctor");
        assertThat(url.getAddress()).isEqualTo("172.24.0.10:20881");
    }

    @Test void emptyOrUnverifiedDiscoveryEvictsPriorInvokers() {
        for (String bad : List.of(provider.replace("dubbo:", "http:"), provider.replace("20881", "9101"),
                provider.replace(".10:", ".11:"), provider.replace("auth-service", "other"),
                provider.replace("timestamp=100", "timestamp=101"), provider.replace("provider&", "consumer&"),
                provider.replace("category=providers", "category=routers"), provider.replace(TYPE, "other.Interface"))) {
            empty(List.of(discovered(bad)));
        }
        empty(List.of(consumer.setProtocol("empty")));
        empty(List.of());
        empty(List.of(URL.valueOf(provider)));
        map.clear();
        empty(List.of(discovered(provider)));
    }

    private URL discovered(String source) {
        URL original = URL.valueOf(source);
        return new DubboServiceAddressURL(original.getUrlAddress(), original.getUrlParam(), consumer, null);
    }

    private void empty(List<URL> addresses) {
        assertThat(HostLoopbackAddressListener.translate(addresses, consumer, map))
                .singleElement().extracting(URL::getProtocol).isEqualTo("empty");
    }
}
