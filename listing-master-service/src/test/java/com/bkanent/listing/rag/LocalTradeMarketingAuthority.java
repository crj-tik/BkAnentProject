package com.bkanent.listing.rag;

import com.bkanent.common.rag.RagAuthEnvelope;
import com.bkanent.common.rag.RagContextAuthorizedMarketingCandidateCheckRequest;
import com.bkanent.common.rag.RagContextAuthorizedMarketingCandidatesRequest;
import com.bkanent.common.rag.RagException;
import com.bkanent.common.rpc.RagPrincipalRpcService;
import com.bkanent.listing.config.ListingAuthorizationProperties;
import com.bkanent.listing.config.ListingRagProperties;
import com.bkanent.listing.rpc.ListingBusinessSourceRpcServiceImpl;
import com.bkanent.listing.source.ListingMarketingCandidateService;
import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.CountDownLatch;

/** Loopback transport for test DTOs; the provider and signed business writes use the actual Listing code. */
public final class LocalTradeMarketingAuthority {
    private LocalTradeMarketingAuthority() { }

    public static void main(String[] args) throws Exception {
        if (args.length != 4) throw new IllegalArgumentException("fixture arguments");
        var fixture = new ListingSigningRegistrationTest();
        fixture.setUp();
        fixture.createApplications();
        fixture.registrationSetup();
        fixture.setupSigning();
        var registration = fixture.startTradeRehearsal();
        var authorization = new ListingAuthorizationProperties();
        authorization.setAuthorityPublicKeys(Map.of("issuer", args[1]));
        var caller = new ListingRagProperties.TrustedCaller();
        caller.setCallerService("marketing-content-service");
        caller.setSecret(args[2]);
        var props = new ListingRagProperties();
        props.setTrustedCallers(Map.of("trade-key", caller));
        var identity = new ListingRagIdentity(props,
                new StaticListableBeanFactory().getBeanProvider(RagPrincipalRpcService.class));
        var provider = new ListingBusinessSourceRpcServiceImpl(identity, authorization, fixture.businessSource,
                new ListingMarketingCandidateService(fixture.businessSource, ""), fixture.json);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var closed = new CountDownLatch(1);
        var state = new JsonNode[1];
        server.createContext("/", exchange -> {
            int status = 200;
            Object result;
            try {
                String path = exchange.getRequestURI().getPath();
                if (!"POST".equals(exchange.getRequestMethod())
                        || !args[3].equals(exchange.getRequestHeaders().getFirst("X-Trade-Rehearsal"))) {
                    status = 403;
                    result = Map.of("error", "FORBIDDEN");
                } else {
                    byte[] bytes = exchange.getRequestBody().readNBytes(32769);
                    if (bytes.length > 32768) throw new IllegalArgumentException("fixture too large");
                    JsonNode body = fixture.json.readTree(bytes);
                    result = switch (path) {
                        case "/approve" -> {
                            if (state[0] != null) throw new IllegalStateException("already approved");
                            state[0] = fixture.approveTradeRehearsal(registration);
                            yield Map.of("accepted", true);
                        }
                        case "/transfer" -> {
                            fixture.completeTradeRehearsal(registration, state[0]);
                            yield Map.of("accepted", true);
                        }
                        case "/candidates" -> provider.marketingCandidates(fixture.json.treeToValue(body.path("request"),
                                RagContextAuthorizedMarketingCandidatesRequest.class),
                                fixture.json.treeToValue(body.path("envelope"), RagAuthEnvelope.class));
                        case "/check" -> provider.checkMarketingCandidate(fixture.json.treeToValue(body.path("request"),
                                RagContextAuthorizedMarketingCandidateCheckRequest.class),
                                fixture.json.treeToValue(body.path("envelope"), RagAuthEnvelope.class));
                        case "/stop" -> Map.of("accepted", true);
                        default -> throw new IllegalArgumentException("unknown fixture operation");
                    };
                }
            } catch (RagException safe) {
                status = 422;
                result = Map.of("error", safe.code().name());
            } catch (Exception | AssertionError failure) {
                failure.printStackTrace(System.err);
                status = 500;
                result = Map.of("error", "DEPENDENCY_UNAVAILABLE");
            }
            try (exchange) {
                var output = fixture.json.writeValueAsBytes(result);
                exchange.sendResponseHeaders(status, output.length);
                exchange.getResponseBody().write(output);
            }
            if (status == 200 && "/stop".equals(exchange.getRequestURI().getPath())) closed.countDown();
        });
        server.start();
        Files.writeString(Path.of(args[0]), Integer.toString(server.getAddress().getPort()));
        try {
            if (!closed.await(2, java.util.concurrent.TimeUnit.MINUTES)) throw new IllegalStateException("fixture timed out");
        } finally {
            server.stop(0);
            fixture.close();
        }
    }
}
