package com.bkanent.marketing.campaign.xiaohongshu;

import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.HttpHost;
import org.apache.hc.core5.http.io.entity.BasicHttpEntity;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.*;

class XiaohongshuHttpsExchangeTest {
    private static final String HOST = "channel.example";
    private final ApplicationContextRunner contexts = new ApplicationContextRunner()
            .withUserConfiguration(XiaohongshuLoginConfiguration.class);

    @Test
    void defaultAndExplicitlyDisabledDoNotCreateAnyTransport() {
        contexts.run(context -> assertThat(context).doesNotHaveBean(XiaohongshuLoginTransport.class));
        contexts.withPropertyValues("marketing.campaign.xiaohongshu.login.enabled=false",
                        "marketing.campaign.xiaohongshu.login.origin=http://invalid.example")
                .run(context -> assertThat(context).doesNotHaveBean(XiaohongshuLoginTransport.class));
    }

    @Test
    void enabledRequiresFixedConfigAndConstructionDoesNotResolveOrConnect() {
        var enabled = contexts.withPropertyValues("marketing.campaign.xiaohongshu.login.enabled=true");
        enabled.run(context -> assertThat(context).hasFailed());
        enabled.withPropertyValues("marketing.campaign.xiaohongshu.login.origin=https://channel.example",
                        "marketing.campaign.xiaohongshu.login.platform-id=0123456789abcdef01234567",
                        "marketing.campaign.xiaohongshu.login.upstream-zone=Asia/Shanghai")
                .run(context -> assertThat(context).hasSingleBean(XiaohongshuLoginTransport.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://channel.example", "https://user@channel.example", "https://channel.example/mcp",
            "https://channel.example/%2e", "https://channel.example?next=x", "https://channel.example#fragment",
            "https://channel.example:0", "https://channel.example:", "https://channel.example:65536",
            "https://127.0.0.1", "https://127.1", "https://0x7f000001", "https://[::1]", "https://sub.localhost",
            "https://channel.example.", "https://channel%2eexample", "https://foo.0x7f"})
    void rejectsOriginsThatCouldChangeTheAuthorityOrOperation(String uri) {
        assertEquals("Invalid Xiaohongshu HTTPS origin",
                assertThrows(IllegalArgumentException.class, () -> XiaohongshuHttpsExchange.validateOrigin(uri)).getMessage());
    }

    @Test
    void usesFixedHttpsOriginAndDirectNoFollowupClient() throws Exception {
        var origin = XiaohongshuHttpsExchange.validateOrigin("https://CHANNEL.example:9443/");
        assertEquals("https://channel.example:9443/", origin.toString());
        var route = XiaohongshuHttpsExchange.directRoute(origin, new HttpHost("https", HOST, 9443));
        assertNull(route.getProxyHost());
        assertTrue(route.isSecure());
        assertThrows(IOException.class, () -> XiaohongshuHttpsExchange.directRoute(origin, new HttpHost("http", HOST, 9443)));
        assertThrows(IOException.class, () -> XiaohongshuHttpsExchange.directRoute(origin, new HttpHost("https", HOST, 443)));
        assertThrows(IOException.class, () -> XiaohongshuHttpsExchange.directRoute(origin, new HttpHost("https", "other.example", 9443)));
        assertThrows(IOException.class, () -> XiaohongshuHttpsExchange.directRoute(origin, new HttpHost("https",
                InetAddress.getByAddress(new byte[]{8, 8, 8, 8}), HOST, 9443)));
    }

    @Test
    void usesAnImmutableFullAnswerAndRejectsPublicToPrivateChangesAndUnexpectedHosts() throws Exception {
        var public4 = XiaohongshuPublicDns.parseRecord("8.8.8.8", false);
        var public6 = XiaohongshuPublicDns.parseRecord("2606:4700::1111", true);
        var private4 = XiaohongshuPublicDns.parseRecord("10.0.0.1", false);
        var mutable = new ArrayList<>(List.of(public4, public6));
        var answers = new AtomicReference<List<InetAddress>>(mutable);
        var lookups = new AtomicInteger();
        try (var dns = new XiaohongshuPublicDns(HOST, host -> {
            assertEquals(HOST, host);
            lookups.incrementAndGet();
            return answers.get();
        })) {
            var validated = dns.resolve(HOST);
            mutable.add(private4);
            assertEquals(List.of(public4, public6), List.of(validated));
            assertThrows(UnknownHostException.class, () -> dns.resolve(HOST));
            answers.set(List.of());
            assertThrows(UnknownHostException.class, () -> dns.resolve(HOST));
            assertThrows(UnknownHostException.class, () -> dns.resolve("different.example"));
            assertEquals(3, lookups.get());
        }
    }

    @Test
    void realClientRejectsMixedDnsAnswersBeforeItCreatesASocket() throws Exception {
        var origin = XiaohongshuHttpsExchange.validateOrigin("https://channel.example");
        var publicAddress = XiaohongshuPublicDns.parseRecord("8.8.8.8", false);
        var privateAddress = XiaohongshuPublicDns.parseRecord("fc00::1", true);
        try (var dns = new XiaohongshuPublicDns(HOST, host -> List.of(publicAddress, privateAddress));
                var http = XiaohongshuHttpsExchange.directClient(origin, dns, proxy -> {
                    throw new AssertionError("No socket must be created for a rejected answer set");
                })) {
            assertThrows(UnknownHostException.class,
                    () -> http.executeOpen(null, new HttpGet(origin.resolve("/api/v1/login/status")), null));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.0.0.0", "10.0.0.1", "100.64.0.1", "127.0.0.1", "169.254.169.254", "172.16.0.1",
            "192.0.0.9", "192.0.2.1", "192.168.0.1", "198.18.0.1", "198.51.100.1", "203.0.113.1", "224.0.0.1",
            "240.0.0.1", "255.255.255.255", "::", "::1", "64:ff9b::10.0.0.1", "2001::1", "2001:db8::1",
            "2002:a00:1::", "3fff::1", "fc00::1", "fe80::1", "fec0::1", "ff02::1"})
    void rejectsNonPublicAddresses(String literal) throws Exception {
        assertFalse(XiaohongshuPublicDns.isPublic(XiaohongshuPublicDns.parseRecord(literal, literal.contains(":"))));
    }

    @Test
    void capsResponseReadsWithOrWithoutContentLengthAndRejectsCompressionAndInvalidUtf8() throws Exception {
        var bytes = new byte[]{'t', 'e', 's', 't'};
        var unknownSize = new BasicHttpEntity(new ByteArrayInputStream(bytes), ContentType.APPLICATION_JSON);
        assertThrows(IOException.class, () -> XiaohongshuHttpsExchange.readBody(unknownSize, 3));
        var declaredSize = new BasicHttpEntity(new ByteArrayInputStream(bytes), 4, ContentType.APPLICATION_JSON);
        assertThrows(IOException.class, () -> XiaohongshuHttpsExchange.readBody(declaredSize, 3));
        assertEquals("test", XiaohongshuHttpsExchange.readBody(declaredSize, 4));
        var compressed = new BasicHttpEntity(new ByteArrayInputStream(bytes), ContentType.APPLICATION_JSON, "gzip");
        assertThrows(IOException.class, () -> XiaohongshuHttpsExchange.readBody(compressed, 4));
        var invalidUtf8 = new BasicHttpEntity(new ByteArrayInputStream(new byte[]{(byte) 0xff}), ContentType.APPLICATION_JSON);
        assertThrows(IOException.class, () -> XiaohongshuHttpsExchange.readBody(invalidUtf8, 4));
    }

    @Test
    void rejectsMappedAaaaEvenWhenTheMappedIpv4IsPublic() {
        assertThrows(UnknownHostException.class, () -> XiaohongshuPublicDns.parseRecord("::ffff:8.8.8.8", true));
        assertThrows(UnknownHostException.class, () -> XiaohongshuPublicDns.parseRecord("channel.example", true));
    }
}
