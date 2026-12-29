package com.bkanent.gateway.filter;

import com.bkanent.common.authz.InterviewOwnerGuestIngress;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.core.io.buffer.DataBufferLimitException;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpRequestDecorator;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import java.nio.charset.StandardCharsets;
import java.util.List;
import static org.springframework.cloud.gateway.support.ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR;

/** 不签发用户票，仅转发受限凭证至精确Interview权威服务。 */
final class GatewayOwnerGuestIngress {
    private GatewayOwnerGuestIngress(){}
    static Mono<Void> filter(ServerWebExchange exchange,GatewayFilterChain chain,int limit){
        if(limit<=0||limit>InterviewOwnerGuestIngress.MAX_BODY_BYTES)return reject(exchange,503,"AUTHORIZATION_UNAVAILABLE");
        var request=exchange.getRequest();
        var entry=InterviewOwnerGuestIngress.match(request.getMethod().name(),request.getURI().getRawPath());
        if(entry==null||request.getURI().getRawQuery()!=null||request.getURI().getRawFragment()!=null
                ||request.getHeaders().keySet().stream().anyMatch(InterviewOwnerGuestIngress::conflictingHeader)
                ||request.getHeaders().containsKey(HttpHeaders.CONTENT_ENCODING))return reject(exchange,403,"PERMISSION_DENIED");
        if(!interviewRoute(exchange.getAttribute(GATEWAY_ROUTE_ATTR)))return reject(exchange,503,"AUTHORIZATION_UNAVAILABLE");
        var headers=request.getHeaders();var credential=headers.get(InterviewOwnerGuestIngress.RESPOND_CREDENTIAL);
        if(InterviewOwnerGuestIngress.requiresCredential(entry)){
            if(credential==null||credential.size()!=1||!InterviewOwnerGuestIngress.validCredential(credential.get(0)))
                return reject(exchange,401,"AUTHENTICATION_REQUIRED");
        }else if(credential!=null)return reject(exchange,403,"PERMISSION_DENIED");
        var ids=headers.get("X-Req-Id");
        if(ids!=null&&(entry!=InterviewOwnerGuestIngress.Entry.TURN||ids.size()!=1||!InterviewOwnerGuestIngress.canonicalRequestId(ids.get(0))))
            return reject(exchange,400,"INVALID_ARGUMENT");
        boolean writes=entry==InterviewOwnerGuestIngress.Entry.EXCHANGE||entry==InterviewOwnerGuestIngress.Entry.TURN;
        try{
            var ct=headers.getContentType();
            if(writes&&(ct==null||!MediaType.APPLICATION_JSON.equalsTypeAndSubtype(ct)
                    ||ct.getCharset()!=null&&!StandardCharsets.UTF_8.equals(ct.getCharset())
                    ||headers.get(HttpHeaders.CONTENT_TYPE).size()!=1)
                    ||!writes&&headers.getContentLength()>0)return reject(exchange,415,"UNSUPPORTED_AUTHORIZATION_BODY");
        }catch(IllegalArgumentException invalid){return reject(exchange,415,"UNSUPPORTED_AUTHORIZATION_BODY");}
        if(headers.getContentLength()>limit)return reject(exchange,413,"AUTHORIZATION_BODY_TOO_LARGE");
        return DataBufferUtils.join(request.getBody(),limit).map(buf->{
            try{byte[] body=new byte[buf.readableByteCount()];buf.read(body);return body;}
            finally{DataBufferUtils.release(buf);}
        }).defaultIfEmpty(new byte[0]).flatMap(bytes->{
            if(!InterviewOwnerGuestIngress.validBody(entry,bytes,headers.getFirst("X-Req-Id")))return reject(exchange,400,"INVALID_ARGUMENT");
            var clean=request.mutate().headers(h->{
                for(String name:List.copyOf(h.keySet()))if(!InterviewOwnerGuestIngress.forwardHeader(name))h.remove(name);
                h.setContentLength(bytes.length);
            }).build();
            var forward=new ServerHttpRequestDecorator(clean){
                @Override public Flux<org.springframework.core.io.buffer.DataBuffer> getBody(){
                    return Flux.defer(()->bytes.length==0?Flux.empty():Flux.just(exchange.getResponse().bufferFactory().wrap(bytes)));
                }
            };
            noStore(exchange);
            return chain.filter(exchange.mutate().request(forward).build());
        }).onErrorResume(DataBufferLimitException.class,invalid->reject(exchange,413,"AUTHORIZATION_BODY_TOO_LARGE"))
                // 受限入口的未预料异常也不能把秘密带入全局异常日志；已开始的流由客户端按原请求恢复。
                .onErrorResume(Exception.class,failed->exchange.getResponse().isCommitted()
                        ?Mono.empty():reject(exchange,503,"OWNER_GUEST_UNAVAILABLE"));
    }
    static boolean interviewRoute(Route route){
        if(route==null||!"interview-service".equals(route.getId())||!route.getFilters().isEmpty())return false;
        var uri=route.getUri();
        return "lb".equals(uri.getScheme())&&"interview-service".equals(uri.getHost())&&uri.getPort()==-1
                &&uri.getUserInfo()==null&&uri.getRawQuery()==null&&uri.getRawFragment()==null
                &&(uri.getRawPath()==null||uri.getRawPath().isEmpty()||"/".equals(uri.getRawPath()));
    }
    static void noStore(ServerWebExchange exchange){
        exchange.getResponse().getHeaders().setCacheControl("no-store");
        exchange.getResponse().getHeaders().set("Referrer-Policy","no-referrer");
    }
    static Mono<Void> reject(ServerWebExchange exchange,int status,String code){
        noStore(exchange);exchange.getResponse().setStatusCode(HttpStatusCode.valueOf(status));
        exchange.getResponse().getHeaders().setContentType(MediaType.APPLICATION_JSON);
        byte[] body=("{\"success\":false,\"code\":\""+code+"\"}").getBytes(StandardCharsets.UTF_8);
        return exchange.getResponse().writeWith(Mono.just(exchange.getResponse().bufferFactory().wrap(body)));
    }
}
