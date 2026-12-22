package com.bkanent.gateway.filter;

import com.bkanent.common.authz.HrHandoffIngress;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.gateway.config.GatewayAccessProperties;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import reactor.core.publisher.Mono;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.cloud.gateway.support.ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR;

class GatewayHrHandoffIngressTest {
    @Test void trustedServiceOnlyUsesExactLocalRouteAndForwardsTheOriginalBytes() throws Exception {
        var gen=KeyPairGenerator.getInstance("Ed25519"); var trusted=gen.generateKeyPair(); var outsider=gen.generateKeyPair();
        var env=new MockEnvironment().withProperty("server.address","127.0.0.1")
                .withProperty(HrHandoffIngress.KEY_ID,"hr-key").withProperty(HrHandoffIngress.PUBLIC_KEY,ServiceIdentityCrypto.encodePublicKey(trusted.getPublic()));
        var filter=new GatewayHrHandoffIngress(env);
        long now=Instant.now().getEpochSecond();
        String nonce=Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
        var command=new HrHandoffIngress.Request(UUID.randomUUID(),HrHandoffIngress.Kind.TRANSFER,103,105,"合成调店原因");
        byte[] good=HrHandoffIngress.sign(command,"hr-key",nonce,now,now+30,trusted.getPrivate()).wire();
        byte[] bad=HrHandoffIngress.sign(command,"hr-key",nonce,now,now+30,outsider.getPrivate()).wire();
        var real=exchange(HrHandoffIngress.PATH,"127.0.0.1","marketing-content-service","http://127.0.0.1:12345",good,false);
        var forwarded=new AtomicBoolean();
        filter.filter(real,target->{
            assertNull(target.getRequest().getHeaders().getFirst("X-User-Id"));
            assertNull(target.getRequest().getHeaders().getFirst("X-Bkanent-Role"));
            assertNull(target.getRequest().getHeaders().getFirst(HttpHeaders.AUTHORIZATION));
            return DataBufferUtils.join(target.getRequest().getBody()).doOnNext(buf->{
                try {
                    byte[] body=new byte[buf.readableByteCount()];buf.read(body);assertArrayEquals(good,body);forwarded.set(true);
                } finally { DataBufferUtils.release(buf); }
            }).then();
        }).block();
        assertTrue(forwarded.get());
        var rejected=exchange(HrHandoffIngress.PATH,"127.0.0.1","marketing-content-service","http://127.0.0.1:12345",bad,false);
        filter.filter(rejected,e->fail("错误专用身份不能转发")).block(); assertEquals(403,rejected.getResponse().getStatusCode().value());
        var bearer=exchange(HrHandoffIngress.PATH,"127.0.0.1","marketing-content-service","http://127.0.0.1:12345",good,true);
        filter.filter(bearer,e->fail("普通登录不能与 HR 操作合用")).block(); assertEquals(403,bearer.getResponse().getStatusCode().value());
        var query=exchange(HrHandoffIngress.PATH+"?actor=103","127.0.0.1","marketing-content-service","http://127.0.0.1:12345",good,false);
        filter.filter(query,e->fail("请求不能添加身份参数")).block(); assertEquals(403,query.getResponse().getStatusCode().value());
        var offLoopback=exchange(HrHandoffIngress.PATH,"192.0.2.1","marketing-content-service","http://127.0.0.1:12345",good,false);
        filter.filter(offLoopback,e->fail("非回环测试来源不能转发")).block(); assertEquals(403,offLoopback.getResponse().getStatusCode().value());
        var wrongTarget=exchange(HrHandoffIngress.PATH,"127.0.0.1","customer-service","http://127.0.0.1:12345",good,false);
        filter.filter(wrongTarget,e->fail("不允许其它服务目标")).block(); assertEquals(503,wrongTarget.getResponse().getStatusCode().value());
        var off=exchange(HrHandoffIngress.PATH,"127.0.0.1","marketing-content-service","http://127.0.0.1:12345",good,false);
        new AuthTokenFilter(new GatewayAccessProperties()).filter(off,e->fail("默认关闭不能转发")).block();
        assertEquals(404,off.getResponse().getStatusCode().value());
        System.out.println("HR_REBUILD_GATEWAY_EXACT_SIGNATURE_AND_DEFAULT_OFF_OK");
    }
    private static MockServerWebExchange exchange(String path,String address,String id,String uri,byte[] body,boolean bearer) {
        var req=MockServerHttpRequest.post(path).remoteAddress(new InetSocketAddress(address,29991))
                .header(HttpHeaders.CONTENT_TYPE,"text/plain").header("X-User-Id","105").header("X-Bkanent-Role","ADMIN");
        if (bearer) req.header(HttpHeaders.AUTHORIZATION,"Bearer synthetic");
        var e=MockServerWebExchange.from(req.body(new String(body,StandardCharsets.US_ASCII)));
        e.getAttributes().put(GATEWAY_ROUTE_ATTR,Route.async().id(id).uri(uri).predicate(it->true).build());
        return e;
    }
}
