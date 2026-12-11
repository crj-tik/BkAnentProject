package com.bkanent.gateway.filter;

import com.bkanent.common.authz.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.gateway.config.GatewayAuthorizationProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.reactive.ReactorHttpHandlerAdapter;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.server.adapter.WebHttpHandlerBuilder;
import org.springframework.web.util.pattern.PathPatternParser;
import reactor.core.publisher.Mono;
import reactor.netty.http.server.HttpServer;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static java.nio.file.StandardOpenOption.CREATE_NEW;
import static java.nio.file.StandardOpenOption.WRITE;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.cloud.gateway.support.ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR;

@EnabledIfSystemProperty(named = "localDraftRehearsalId", matches = "[A-Za-z0-9_-]{1,50}")
public class LocalTradeGatewayClasspathTest {
    private static final List<String> OWNER = List.of("listing.read", "marketing.draft.write.own");
    private static final List<String> REVIEWER = List.of("listing.read", "marketing.draft.write.own", "marketing.draft.review.own");

    @Test
    void exportsGatewayTestRuntimeClasspath() throws Exception {
        String classpath = System.getProperty("surefire.test.class.path");
        assertFalse(classpath.isBlank());
        Files.writeString(Path.of("target", "local-draft-" + System.getProperty("localDraftRehearsalId") + ".classpath"),
                classpath, CREATE_NEW, WRITE);
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 1) throw new IllegalArgumentException("fixture control directory required");
        Path work = Path.of(args[0]);
        var keygen = KeyPairGenerator.getInstance("Ed25519");
        var gateway = keygen.generateKeyPair();
        var pem = work.resolve("gateway-signing.pem");
        Files.writeString(pem, "-----BEGIN PRIVATE KEY-----\n"
                + Base64.getEncoder().encodeToString(gateway.getPrivate().getEncoded()) + "\n-----END PRIVATE KEY-----\n");
        PrivateKey authority = java.security.KeyFactory.getInstance("Ed25519")
                .generatePrivate(new PKCS8EncodedKeySpec(Files.readAllBytes(work.resolve("fixture-authority.pkcs8"))));
        var cfg = new YamlPropertySourceLoader().load("rehearsal", new FileSystemResource("../nacos/gateway.yaml")).get(0);
        String service = "marketing-content-service";
        String prefix = "spring.cloud.gateway.server.webflux.routes[";
        int idx = 0;
        while (cfg.containsProperty(prefix + idx + "].id") && !service.equals(cfg.getProperty(prefix + idx + "].id"))) idx++;
        String routeKey = prefix + idx + "]";
        String pattern = (String) cfg.getProperty(routeKey + ".predicates[0]");
        if (pattern == null || !pattern.startsWith("Path=") || cfg.containsProperty(routeKey + ".filters[0]")
                || cfg.containsProperty(routeKey + ".predicates[1]")) throw new IllegalStateException("unsupported Marketing route");
        String audience = (String) cfg.getProperty("gateway.authorization.route-audiences." + service);
        var props = new GatewayAuthorizationProperties();
        props.setEnabled(true);
        props.setKeyId("gateway-key");
        props.setPrivateKeyPath(pem.toString());
        props.setAuthorityPublicKeys(Map.of("issuer", Files.readString(work.resolve("fixture-authority.public"))));
        props.setRouteAudiences(Map.of(service, audience));
        var filter = new GatewayAuthorizationFilter(props);
        var auth = mock(AuthAuthorizationRpcService.class);
        ReflectionTestUtils.setField(filter, "authorizationRpcService", auth);
        when(auth.resolveRequestAuthorization(anyString(), any(), any())).thenAnswer(call ->
                authorize(call.getArgument(0), call.getArgument(1), call.getArgument(2), gateway, authority));

        var path = new PathPatternParser().parse(pattern.substring(5));
        var route = Route.async().id(service).uri((String) cfg.getProperty(routeKey + ".uri"))
                .predicate(exchange -> path.matches(exchange.getRequest().getPath().pathWithinApplication())).build();
        int marketingPort = Integer.parseInt(Files.readString(work.resolve("marketing.port")));
        var marketing = WebClient.builder().baseUrl("http://127.0.0.1:" + marketingPort).build();
        var handler = WebHttpHandlerBuilder.webHandler(exchange -> {
            if (!path.matches(exchange.getRequest().getPath().pathWithinApplication())) {
                exchange.getResponse().setStatusCode(HttpStatus.NOT_FOUND);
                return exchange.getResponse().setComplete();
            }
            exchange.getAttributes().put(GATEWAY_ROUTE_ATTR, route);
            return filter.filter(exchange, accepted -> {
                var request = accepted.getRequest();
                var uri = request.getURI();
                String target = uri.getRawPath() + (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery());
                // 保留实际网关生成的签名信封和请求字节，隔离转发不依赖真实服务发现。
                return DataBufferUtils.join(request.getBody()).map(buffer -> {
                    try {
                        byte[] bytes = new byte[buffer.readableByteCount()];
                        buffer.read(bytes);
                        return bytes;
                    } finally {
                        DataBufferUtils.release(buffer);
                    }
                }).defaultIfEmpty(new byte[0]).flatMap(bytes -> {
                    var outbound = marketing.method(request.getMethod()).uri(target).headers(headers -> {
                        headers.set(HttpHeaders.AUTHORIZATION, request.getHeaders().getFirst(HttpHeaders.AUTHORIZATION));
                        headers.set(AuthzTransportHeaders.REQUEST_BINDING_HEADER,
                                request.getHeaders().getFirst(AuthzTransportHeaders.REQUEST_BINDING_HEADER));
                        headers.set(AuthzTransportHeaders.RESPONSE_HEADER,
                                request.getHeaders().getFirst(AuthzTransportHeaders.RESPONSE_HEADER));
                        if (request.getHeaders().getContentType() != null) headers.setContentType(request.getHeaders().getContentType());
                    });
                    return (bytes.length == 0 ? outbound : outbound.bodyValue(bytes)).exchangeToMono(response -> {
                        accepted.getResponse().setStatusCode(response.statusCode());
                        for (String name : List.of(HttpHeaders.CACHE_CONTROL, HttpHeaders.CONTENT_TYPE)) {
                            List<String> values = response.headers().header(name);
                            if (!values.isEmpty()) accepted.getResponse().getHeaders().put(name, values);
                        }
                        return response.bodyToMono(byte[].class).defaultIfEmpty(new byte[0]).flatMap(content ->
                                content.length == 0 ? accepted.getResponse().setComplete() : accepted.getResponse().writeWith(
                                        Mono.just(accepted.getResponse().bufferFactory().wrap(content))));
                    });
                });
            });
        }).build();
        var server = HttpServer.create().host("127.0.0.1").port(0).handle(new ReactorHttpHandlerAdapter(handler)).bindNow();
        Files.writeString(work.resolve("gateway.port"), Integer.toString(server.port()));
        server.onDispose().block(java.time.Duration.ofMinutes(3));
    }

    private static AuthzResponse authorize(String token, RequestBinding binding, CallerProof proof,
                                           KeyPair gateway, PrivateKey authority) {
        long now = Instant.now().getEpochSecond();
        String requestHash = AuthzCanonicalHash.resolveRequestHash(token, binding);
        AuthzSignature.verifyCallerProof(proof, "gateway", "auth-service",
                AuthzRpcOperation.RESOLVE_REQUEST_AUTHORIZATION, binding.requestId(), requestHash, binding.nonce(),
                Set.of(AuthzRpcOperation.RESOLVE_REQUEST_AUTHORIZATION), Map.of("gateway-key", gateway.getPublic()), Instant.ofEpochSecond(now));
        String actor = switch (token) {
            case "other-broker" -> "999";
            case "case-rights-reviewer" -> "777";
            default -> "123";
        };
        var ops = switch (token) {
            case "owner", "other-broker" -> OWNER;
            case "owner-review" -> REVIEWER;
            case "owner-read" -> List.of("listing.read");
            case "case-rights-reviewer" -> List.of("marketing.campaign.rights.review");
            case "case-owner-publish" -> List.of("marketing.campaign.publish");
            default -> throw new AuthzException(AuthzErrorCode.AUTHENTICATION_FAILED);
        };
        var ids = token.equals("case-rights-reviewer") || token.equals("case-owner-publish")
                ? Map.of(AuthzContract.DEPARTMENT_IDENTITY, 81L) : Map.of("BROKER", 41L);
        var snapshot = AuthzSignature.sign(new AuthorizationSnapshot(actor, 1, 1, false, ops, null, ids,
                AuthzContract.ALGORITHM, "issuer", null), authority);
        String hash = AuthzCanonicalHash.snapshotHash(snapshot);
        var context = AuthzSignature.sign(new AuthorizationContext(actor, 1, 0, hash, ops, binding.audience(),
                binding.requestId(), null, null, binding.policyDigest(), requestHash, binding.nonce(), now, now + 60,
                now + 300, ids, AuthzContract.ALGORITHM, "issuer", null), authority);
        var fresh = AuthzSignature.sign(new AuthzFreshness(actor, 1, 0, AuthorizationStatus.ACTIVE, hash, now, now + 20,
                binding.nonce(), AuthzContract.ALGORITHM, "issuer", null), authority);
        return new AuthzResponse(snapshot, context, fresh);
    }
}
