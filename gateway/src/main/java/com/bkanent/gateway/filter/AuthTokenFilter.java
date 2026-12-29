package com.bkanent.gateway.filter;

import com.bkanent.common.rpc.AuthPermissionRpcService;
import com.bkanent.common.authz.InterviewOwnerGuestIngress;
import com.bkanent.common.rpc.AuthPrincipalContext;
import com.bkanent.common.rpc.AuthenticatedPrincipal;
import com.bkanent.gateway.config.GatewayAccessProperties;
import org.apache.dubbo.config.annotation.DubboReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.stereotype.Component;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;

/**
 * AuthTokenFilter 认证鉴权过滤器。
 */
@Component
public class AuthTokenFilter implements GlobalFilter, Ordered {

    private static final Logger log = LoggerFactory.getLogger(AuthTokenFilter.class);

    @DubboReference(check = false)
    private AuthPermissionRpcService authPermissionRpcService;

    private final GatewayAccessProperties gatewayAccessProperties;

    private final GatewayAuthorizationFilter authorizationFilter;
    private final GatewayHrHandoffIngress hrHandoff;

    public AuthTokenFilter(GatewayAccessProperties gatewayAccessProperties) {
        this.gatewayAccessProperties = gatewayAccessProperties;
        this.authorizationFilter = null;
        this.hrHandoff = null;
    }

    @org.springframework.beans.factory.annotation.Autowired
    public AuthTokenFilter(GatewayAccessProperties gatewayAccessProperties,
                           org.springframework.beans.factory.ObjectProvider<GatewayAuthorizationFilter> authorization,
                           org.springframework.beans.factory.ObjectProvider<GatewayHrHandoffIngress> hrHandoff) {
        this.gatewayAccessProperties = gatewayAccessProperties;
        this.authorizationFilter = authorization.getIfAvailable();
        this.hrHandoff = hrHandoff.getIfAvailable();
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        var req=exchange.getRequest();
        if(InterviewOwnerGuestIngress.credentialInUrl(req.getURI().getRawPath(),req.getURI().getRawQuery()))
            return GatewayOwnerGuestIngress.reject(exchange,403,"PERMISSION_DENIED");
        boolean guestNamespace=InterviewOwnerGuestIngress.externalNamespace(req.getURI().getRawPath())
                ||InterviewOwnerGuestIngress.externalNamespace(req.getURI().getPath());
        if(req.getURI().getPath().startsWith("/interviews/")&&InterviewOwnerGuestIngress.credentialQuery(req.getURI().getRawQuery()))
            return GatewayOwnerGuestIngress.reject(exchange,403,"PERMISSION_DENIED");
        if(guestNamespace||req.getHeaders().containsKey(InterviewOwnerGuestIngress.RESPOND_CREDENTIAL)){
            // 不加入通用白名单，不调用Auth签发系统用户身份。
            if(!guestNamespace)return GatewayOwnerGuestIngress.reject(exchange,403,"PERMISSION_DENIED");
            if(!gatewayAccessProperties.isOwnerGuestEnabled())return GatewayOwnerGuestIngress.reject(exchange,404,"OWNER_GUEST_NOT_ENABLED");
            if(authorizationFilter==null)return GatewayOwnerGuestIngress.reject(exchange,503,"AUTHORIZATION_UNAVAILABLE");
            return GatewayOwnerGuestIngress.filter(exchange,chain,gatewayAccessProperties.ownerGuestMaxBodyBytes());
        }
        if (com.bkanent.common.authz.HrHandoffIngress.PATH.equals(exchange.getRequest().getURI().getRawPath())) {
            // 仅精确的独立服务入口；不能加入公共白名单或借普通登录转入。
            if(hrHandoff==null) return GatewayHrHandoffIngress.error(exchange,404,"HANDOFF_HR_NOT_ENABLED");
            if(authorizationFilter==null) return GatewayHrHandoffIngress.error(exchange,503,"AUTHORIZATION_UNAVAILABLE");
            return hrHandoff.filter(exchange,chain);
        }
        if (authorizationFilter != null) return authorizationFilter.filter(exchange, chain);
        if (gatewayAccessProperties.isAuthorizationEnabled()) {
            return writeJsonResponse(exchange, HttpStatus.SERVICE_UNAVAILABLE, "授权配置尚未就绪");
        }
        ServerHttpRequest request = stripClientPrincipalHeaders(exchange.getRequest());
        ServerWebExchange sanitizedExchange = exchange.mutate().request(request).build();
        String path = request.getURI().getPath();
        // Refresh authenticates its own refresh token; an expired access token must not block it.
        // Keep this exemption exact: neither alternate methods nor suffixes are public.
        boolean refresh = "/auth/refresh".equals(path) && HttpMethod.POST.equals(request.getMethod());
        if (refresh || gatewayAccessProperties.isWhitelisted(path)) {
            return chain.filter(sanitizedExchange);
        }

        if (authPermissionRpcService == null) {
            log.warn("认证服务未就绪，拒绝访问 path={}", path);
            return writeJsonResponse(sanitizedExchange, HttpStatus.SERVICE_UNAVAILABLE, "认证服务暂不可用");
        }

        String token = normalizeToken(request.getHeaders().getFirst(HttpHeaders.AUTHORIZATION));
        if (token == null || token.isBlank()) {
            log.warn("请求缺少认证令牌 path={}", path);
            return writeJsonResponse(sanitizedExchange, HttpStatus.UNAUTHORIZED, "缺少认证令牌");
        }

        AuthenticatedPrincipal principal;
        try {
            principal = authPermissionRpcService.resolvePrincipal(token);
        } catch (RuntimeException exception) {
            log.warn("认证服务调用失败 path={} reason={}", path, exception.getClass().getSimpleName());
            return writeJsonResponse(sanitizedExchange, HttpStatus.SERVICE_UNAVAILABLE, "认证服务暂不可用");
        }
        if (principal == null || principal.userId() == null) {
            log.warn("认证令牌校验失败 path={}", path);
            return writeJsonResponse(sanitizedExchange, HttpStatus.UNAUTHORIZED, "认证令牌无效");
        }
        ServerHttpRequest authenticatedRequest = request.mutate()
                .header(AuthPrincipalContext.USER_ID_HEADER, String.valueOf(principal.userId()))
                .header(AuthPrincipalContext.MARKER_HEADER, AuthPrincipalContext.MARKER_VALUE)
                .build();
        return chain.filter(sanitizedExchange.mutate().request(authenticatedRequest).build());
    }

    @Override
    public int getOrder() {
        return -300;
    }

    private ServerHttpRequest stripClientPrincipalHeaders(ServerHttpRequest request) {
        return request.mutate().headers(headers -> {
            headers.remove("X-User-Id");
            headers.remove(AuthPrincipalContext.USER_ID_HEADER);
            headers.remove(AuthPrincipalContext.MARKER_HEADER);
        }).build();
    }

    private String normalizeToken(String authorization) {
        if (authorization == null || authorization.isBlank()) {
            return authorization;
        }
        if (authorization.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return authorization.substring(7).trim();
        }
        return authorization.trim();
    }

    private Mono<Void> writeJsonResponse(ServerWebExchange exchange, HttpStatus status, String message) {
        exchange.getResponse().setStatusCode(status);
        exchange.getResponse().getHeaders().setContentType(MediaType.APPLICATION_JSON);
        String body = "{\"success\":false,\"code\":\"" + status.value() + "\",\"message\":\"" + message + "\"}";
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        return exchange.getResponse().writeWith(Mono.just(exchange.getResponse().bufferFactory().wrap(bytes)));
    }
}
