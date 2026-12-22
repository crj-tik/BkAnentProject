package com.bkanent.gateway.filter;

import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.HrHandoffIngress;
import com.bkanent.common.security.ServiceIdentityCrypto;
import java.nio.charset.StandardCharsets;
import java.security.PublicKey;
import java.time.Clock;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.core.io.buffer.DataBufferLimitException;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpRequestDecorator;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import static org.springframework.cloud.gateway.support.ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR;

@Component
@Profile(HrHandoffIngress.PROFILE)
@ConditionalOnProperty(name=HrHandoffIngress.SWITCH,havingValue="true")
final class GatewayHrHandoffIngress {
    private final PublicKey hr;
    private final String keyId;
    private final Clock clock=Clock.systemUTC();
    GatewayHrHandoffIngress(Environment env) {
        if (!"127.0.0.1".equals(env.getProperty("server.address"))) throw new IllegalStateException("隔离 HR 网关只允许显式回环");
        this.keyId=env.getRequiredProperty(HrHandoffIngress.KEY_ID);
        if(!keyId.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,95}")) throw new IllegalStateException("隔离 HR 专用 key ID 缺失");
        this.hr=ServiceIdentityCrypto.decodePublicKey(env.getRequiredProperty(HrHandoffIngress.PUBLIC_KEY));
    }
    Mono<Void> filter(ServerWebExchange raw,GatewayFilterChain chain) {
        var req=raw.getRequest();
        var addr=req.getRemoteAddress();
        if (!HttpMethod.POST.equals(req.getMethod()) || !HrHandoffIngress.PATH.equals(req.getURI().getRawPath())
                || req.getURI().getRawQuery()!=null || addr==null || addr.getAddress()==null || !addr.getAddress().isLoopbackAddress()
                || req.getHeaders().containsKey(HttpHeaders.AUTHORIZATION) || req.getHeaders().containsKey(HttpHeaders.CONTENT_ENCODING))
            return error(raw,403,"PERMISSION_DENIED");
        var route=raw.<Route>getAttribute(GATEWAY_ROUTE_ATTR);
        if (!isMarketingLoopback(route)) return error(raw,503,"AUTHORIZATION_UNAVAILABLE");
        try {
            var type=req.getHeaders().getContentType();
            if (type==null || !MediaType.TEXT_PLAIN.isCompatibleWith(type)) return error(raw,415,"UNSUPPORTED_AUTHORIZATION_BODY");
        } catch (IllegalArgumentException malformed) { return error(raw,415,"UNSUPPORTED_AUTHORIZATION_BODY"); }
        if(req.getHeaders().getContentLength()>HrHandoffIngress.MAX_BYTES) return error(raw,413,"AUTHORIZATION_BODY_TOO_LARGE");
        return DataBufferUtils.join(req.getBody(),HrHandoffIngress.MAX_BYTES).map(buf->{
            try { byte[] bytes=new byte[buf.readableByteCount()];buf.read(bytes);return bytes; }
            finally { DataBufferUtils.release(buf); }
        }).defaultIfEmpty(new byte[0]).flatMap(bytes->{
            try { HrHandoffIngress.verify(bytes,req.getMethod().name(),req.getURI().getRawPath(),req.getURI().getRawQuery(),keyId,hr,clock.instant()); }
            catch (AuthzException failed) { return error(raw,403,"PERMISSION_DENIED"); }
            var clean=GatewayAuthorizationFilter.stripTrustedHeaders(req).mutate().headers(h->{
                h.remove(HttpHeaders.TRANSFER_ENCODING); h.setContentLength(bytes.length);
            }).build();
            var forward=new ServerHttpRequestDecorator(clean) {
                @Override public Flux<org.springframework.core.io.buffer.DataBuffer> getBody() {
                    return Flux.defer(()->Flux.just(raw.getResponse().bufferFactory().wrap(bytes)));
                }
            };
            // 转发完全相同字节，由 Marketing 再验一次；不签发用户上下文，不调用 Auth 或 HR。
            return chain.filter(raw.mutate().request(forward).build());
        }).onErrorResume(DataBufferLimitException.class,failed->error(raw,413,"AUTHORIZATION_BODY_TOO_LARGE"));
    }
    private static boolean isMarketingLoopback(Route route) {
        if(route==null || !"marketing-content-service".equals(route.getId()) || !route.getFilters().isEmpty()) return false;
        var uri=route.getUri();
        return "http".equals(uri.getScheme()) && "127.0.0.1".equals(uri.getHost()) && uri.getPort()>0
                && uri.getUserInfo()==null && uri.getRawQuery()==null && uri.getRawFragment()==null
                && (uri.getRawPath()==null || uri.getRawPath().isEmpty() || "/".equals(uri.getRawPath()));
    }
    static Mono<Void> error(ServerWebExchange exchange,int status,String code) {
        exchange.getResponse().setStatusCode(HttpStatusCode.valueOf(status));
        exchange.getResponse().getHeaders().setContentType(MediaType.APPLICATION_JSON);
        var bytes=("{\"success\":false,\"code\":\""+code+"\"}").getBytes(StandardCharsets.UTF_8);
        return exchange.getResponse().writeWith(Mono.just(exchange.getResponse().bufferFactory().wrap(bytes)));
    }
}
