package com.bkanent.gateway.filter;

import com.bkanent.common.authz.InterviewOwnerGuestIngress;
import com.bkanent.gateway.config.GatewayAccessProperties;
import com.bkanent.gateway.config.GatewayAuthorizationProperties;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;
import static org.springframework.cloud.gateway.support.ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static com.bkanent.common.authz.InterviewOwnerGuestIngress.*;

class GatewayOwnerGuestIngressTest {
    private static final String EX_SECRET="oi1_"+"a".repeat(43);
    private static final String CREDENTIAL="or1_"+"b".repeat(43);
    private static final String ID="12345678-1234-1234-1234-123456789abc";
    private static final String SESSION=SESSION_ROOT+"12/";
    private static final String EX_BODY="{\"sessionId\":\"12\",\"exchangeRef\":\""+EX_SECRET+"\"}";
    private static final String TURN_BODY="{\"content\":\"真实回答\",\"idempotencyKey\":\""+ID+"\"}";

    @SuppressWarnings("unchecked")
    private AuthTokenFilter filter(boolean enabled, GatewayAuthorizationFilter signed){
        var auth=new GatewayAuthorizationProperties();auth.setEnabled(true);auth.setOwnerGuestEnabled(enabled);
        var props=new GatewayAccessProperties();props.setAuthorization(auth);
        ObjectProvider<GatewayAuthorizationFilter> authProvider=mock(ObjectProvider.class);
        ObjectProvider<GatewayHrHandoffIngress> hrProvider=mock(ObjectProvider.class);
        when(authProvider.getIfAvailable()).thenReturn(signed);
        return new AuthTokenFilter(props,authProvider,hrProvider);
    }
    private Route route(String id,String uri) {
        return Route.async().id(id).uri(URI.create(uri)).predicate(exchange->true).build();
    }
    private MockServerWebExchange exchange(MockServerHttpRequest request,Route route){
        var e=MockServerWebExchange.from(request);if(route!=null)e.getAttributes().put(GATEWAY_ROUTE_ATTR,route);return e;
    }
    private Route interview(){return route("interview-service","lb://interview-service");}
    private static MockServerHttpRequest.BodyBuilder post(String path){return MockServerHttpRequest.post(path).contentType(MediaType.APPLICATION_JSON);}
    static final class Capture implements GatewayFilterChain {
        ServerWebExchange next;String body;
        @Override public Mono<Void> filter(ServerWebExchange e){
            next=e;
            return DataBufferUtils.join(e.getRequest().getBody()).map(buf->{
                try{body=buf.toString(StandardCharsets.UTF_8);return body;}finally{DataBufferUtils.release(buf);}
            }).then();
        }
    }
    private void denied(AuthTokenFilter f,MockServerHttpRequest request,Route route,int status){
        var e=exchange(request,route);var capture=new Capture();f.filter(e,capture).block();
        assertNull(capture.next);assertEquals(status,e.getResponse().getStatusCode().value());
        assertEquals("no-store",e.getResponse().getHeaders().getCacheControl());
        String reply=e.getResponse().getBodyAsString().block();assertNotNull(reply);
        assertFalse(reply.contains(EX_SECRET));assertFalse(reply.contains(CREDENTIAL));
    }
    @Test void exactPathsForwardOnlyOriginalBodyAndIndependentCredentialWithoutAuth(){
        var signed=mock(GatewayAuthorizationFilter.class);var f=filter(true,signed);
        var capture=new Capture();var e=exchange(post(EXCHANGE).header("X-Untrusted-Random","do-not-forward").body(EX_BODY),interview());
        f.filter(e,capture).block();
        assertEquals(EX_BODY,capture.body);assertNull(capture.next.getRequest().getHeaders().getFirst("X-Untrusted-Random"));
        assertNull(capture.next.getRequest().getHeaders().getFirst(RESPOND_CREDENTIAL));
        assertEquals("no-store",e.getResponse().getHeaders().getCacheControl());assertEquals("no-referrer",e.getResponse().getHeaders().getFirst("Referrer-Policy"));
        var turn=new Capture();
        f.filter(exchange(post(SESSION+"turns").header(RESPOND_CREDENTIAL,CREDENTIAL).header("X-Req-Id",ID).body(TURN_BODY),interview()),turn).block();
        assertEquals(TURN_BODY,turn.body);assertEquals(CREDENTIAL,turn.next.getRequest().getHeaders().getFirst(RESPOND_CREDENTIAL));
        for(String path:java.util.List.of(SESSION+"current",SESSION+"replies/"+ID)){
            var out=new Capture();f.filter(exchange(MockServerHttpRequest.get(path).header(RESPOND_CREDENTIAL,CREDENTIAL).build(),interview()),out).block();
            assertNotNull(out.next);assertNull(out.body);assertEquals(CREDENTIAL,out.next.getRequest().getHeaders().getFirst(RESPOND_CREDENTIAL));
        }
        verifyNoInteractions(signed);
        // 原内部访谈入口仍交给原版本化授权，不能用受限凭证替代。
        var normal=exchange(MockServerHttpRequest.get("/interviews/12/stream").header("Authorization","Bearer synthetic-user").build(),interview());
        var chain=new Capture();when(signed.filter(normal,chain)).thenReturn(Mono.empty());
        f.filter(normal,chain).block();verify(signed).filter(normal,chain);
    }
    @Test void rejectWrongMethodPathsHeadersQueriesRoutePlainBodyAndDisabled(){
        var signed=mock(GatewayAuthorizationFilter.class);var f=filter(true,signed);
        denied(filter(false,signed),post(EXCHANGE).body(EX_BODY),interview(),404);
        denied(f,MockServerHttpRequest.get(EXCHANGE).build(),interview(),403);
        denied(f,post(EXCHANGE+"/extra").body(EX_BODY),interview(),403);
        denied(f,post(EXCHANGE+"?exchangeRef="+EX_SECRET).body(EX_BODY),interview(),403);
        denied(f,post(EXCHANGE).header("Authorization","Bearer fake").body(EX_BODY),interview(),403);
        denied(f,post(EXCHANGE).header("Cookie","x=y").body(EX_BODY),interview(),403);
        denied(f,post(EXCHANGE).header("X-Bkanent-Authz-Response","forged").body(EX_BODY),interview(),403);
        denied(f,post(EXCHANGE).header("X-Ticket","old").body(EX_BODY),interview(),403);
        denied(f,post(EXCHANGE).header(RESPOND_CREDENTIAL,CREDENTIAL).body(EX_BODY),interview(),403);
        denied(f,post(EXCHANGE).body(EX_BODY),route("other","lb://interview-service"),503);
        denied(f,post(EXCHANGE).body(EX_BODY),route("interview-service","lb://marketing-content-service"),503);
        denied(f,post(EXCHANGE).body(EX_BODY),route("interview-service","http://127.0.0.1:9014"),503);
        denied(f,post(EXCHANGE).body(EX_BODY),null,503);
        denied(f,MockServerHttpRequest.post(EXCHANGE).contentType(MediaType.TEXT_PLAIN).body(EX_BODY),interview(),415);
        denied(f,post(EXCHANGE).body("{\"sessionId\":12,\"exchangeRef\":\""+EX_SECRET+"\",\"sessionId\":12}"),interview(),400);
        denied(f,MockServerHttpRequest.get(SESSION+"current").build(),interview(),401);
        denied(f,MockServerHttpRequest.get(SESSION+"current").header(RESPOND_CREDENTIAL,CREDENTIAL,CREDENTIAL).build(),interview(),401);
        denied(f,MockServerHttpRequest.get(SESSION_ROOT+"012/current").header(RESPOND_CREDENTIAL,CREDENTIAL).build(),interview(),403);
        denied(f,MockServerHttpRequest.get(SESSION+"replies/"+ID.toUpperCase(java.util.Locale.ROOT)).header(RESPOND_CREDENTIAL,CREDENTIAL).build(),interview(),403);
        denied(f,post(SESSION+"turns").header(RESPOND_CREDENTIAL,CREDENTIAL).header("X-Req-Id","22345678-1234-1234-1234-123456789abc").body(TURN_BODY),interview(),400);
        denied(f,post(SESSION+"turns").header(RESPOND_CREDENTIAL,CREDENTIAL).body("{\"content\":\""+EX_SECRET+"\",\"idempotencyKey\":\""+ID+"\"}"),interview(),400);
        denied(f,MockServerHttpRequest.get("/interviews/12/stream").header(RESPOND_CREDENTIAL,CREDENTIAL).build(),interview(),403);
        denied(f,MockServerHttpRequest.get("/marketing/foo").header(RESPOND_CREDENTIAL,CREDENTIAL).build(),route("marketing-content-service","lb://marketing-content-service"),403);
        verifyNoInteractions(signed);
        System.out.println("SALES36_GUEST_GATEWAY_EXACT_ROUTE_METHOD_HEADER_QUERY_AND_SECRET_FAIL_CLOSED_OK");
    }
    @Test void credentialShapedOrdinaryUrlNeverReachesAuthOrLogs(){
        var signed=mock(GatewayAuthorizationFilter.class);var f=filter(true,signed);
        var logger=(ch.qos.logback.classic.Logger)org.slf4j.LoggerFactory.getLogger(RequestLoggingFilter.class);
        var events=new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        events.start();logger.addAppender(events);
        try{
            var capture=new Capture();
            var paths=java.util.List.of("/auth/"+EX_SECRET,"/marketing/detail?arbitrary="+CREDENTIAL,
                    "/listings/%6F%69%31%5F"+"a".repeat(43),
                    "/agent/search?%6F%72%31%5F"+"b".repeat(43)+"=x");
            for(String path:paths){
                var request=MockServerHttpRequest.method(HttpMethod.GET,URI.create(path)).build();
                var e=exchange(request,route("other","lb://agent-service"));
                new RequestLoggingFilter().filter(e,next->f.filter(next,capture)).block();
                assertEquals(403,e.getResponse().getStatusCode().value());assertNull(capture.next);
                assertFalse(e.getResponse().getBodyAsString().block().contains(EX_SECRET));
            }
            verifyNoInteractions(signed);
            assertTrue(events.list.stream().anyMatch(event->event.getFormattedMessage().contains("/interviews/external/[受限]")));
            for(var event:events.list){
                String message=event.getFormattedMessage();
                assertFalse(message.contains(EX_SECRET));assertFalse(message.contains(CREDENTIAL));
                assertFalse(message.contains("%6F%69%31%5F"));assertFalse(message.contains("%6F%72%31%5F"));
            }
            // 不对普通查询名称/短文本扩展拦截，原授权仍被调用。
            var regular=exchange(MockServerHttpRequest.get("/agent/search?arbitrary=oi1_short").build(),route("agent-service","lb://agent-service"));
            var normal=new Capture();when(signed.filter(regular,normal)).thenReturn(Mono.empty());
            f.filter(regular,normal).block();verify(signed).filter(regular,normal);
            System.out.println("SALES36_GUEST_URL_SHAPE_REJECTED_BEFORE_AUTH_AND_REDACTED_LOGS_OK");
        }finally{logger.detachAppender(events);events.stop();}
    }
}
