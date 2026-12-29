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
import java.util.UUID;
import java.util.concurrent.CountDownLatch;

/** Loopback transport for test DTOs; the provider and signed business writes use the actual Listing code. */
public final class LocalTradeMarketingAuthority {
    private static final String TRANSFERRED_AT = "2026-12-02T09:00:00Z";

    private LocalTradeMarketingAuthority() { }

    public static void main(String[] args) throws Exception {
        if (args.length != 4) throw new IllegalArgumentException("fixture arguments");
        var fixture = new ListingSigningRegistrationTest();
        fixture.setUp();
        fixture.createApplications();
        fixture.registrationSetup();
        fixture.setupSigning();
        var history = fixture.openTradeProspectHistory();
        var registration = new ListingSigningCollaborationHttpTest().registerDualForTradeRehearsal(fixture);
        var authorization = new ListingAuthorizationProperties();
        authorization.setAuthorityPublicKeys(Map.of("issuer", args[1], "fixture-auth", args[1]));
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
        var state = new TradeStage();
        // HttpServer processes this loopback fixture serially on its default executor.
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
                        case "/seed-sale-page" -> {
                            if (state.approval != null || state.paging) throw new IllegalStateException("sale paging stage");
                            fixture.seedTradeCandidatePaging();
                            state.paging = true;
                            yield Map.of("accepted", true);
                        }
                        case "/clear-sale-page" -> {
                            if (!state.paging) throw new IllegalStateException("sale paging stage");
                            fixture.clearTradeCandidatePaging();
                            state.paging = false;
                            yield Map.of("accepted", true);
                        }
                        case "/seed-ordinary-delist" -> {
                            fixture.seedOrdinaryDelistForTradeRehearsal();
                            yield Map.of("accepted", true);
                        }
                        case "/approve" -> {
                            if (state.approval != null) throw new IllegalStateException("already approved");
                            state.approval = fixture.approveTradeRehearsal(registration);
                            fixture.assertTradeProspectClosed(history, "approved");
                            yield state.approval;
                        }
                        case "/return-evidence" -> {
                            if (state.approval == null || state.firstEvidence != null) {
                                throw new IllegalStateException("return requires an approved signing without evidence");
                            }
                            state.firstEvidence = fixture.returnTradeEvidenceForRehearsal(registration, state.approval, TRANSFERRED_AT);
                            yield Map.of("accepted", true);
                        }
                        case "/supplement" -> {
                            if (state.firstEvidence == null || state.supplement != null) {
                                throw new IllegalStateException("supplement requires returned evidence");
                            }
                            state.supplement = fixture.submitSupplementForTradeRehearsal(
                                    registration, state.approval, TRANSFERRED_AT, state.firstEvidence);
                            yield Map.of("accepted", true);
                        }
                        case "/transfer" -> {
                            if (state.supplement == null || state.completed) {
                                throw new IllegalStateException("completion requires submitted supplement");
                            }
                            var completion = fixture.completeSupplementForTradeRehearsal(registration, state.supplement);
                            state.completion = completion;
                            fixture.assertTradeProspectClosed(history, "transferred");
                            state.completed = true;
                            yield completion;
                        }
                        case "/advance-listing-version" -> {
                            if (!state.completed) throw new IllegalStateException("version scenario requires a completed case");
                            fixture.advanceMarketingListingVersionForRehearsal();
                            yield Map.of("accepted", true);
                        }
                        case "/remove-current-owner" -> {
                            if (!state.completed) throw new IllegalStateException("owner scenario requires a completed case");
                            fixture.removeMarketingOwnerForRehearsal();
                            yield Map.of("accepted", true);
                        }
                        case "/restore-test-owner" -> {
                            if (!state.completed) throw new IllegalStateException("owner scenario requires a completed case");
                            fixture.restoreMarketingOwnerForRehearsal();
                            yield Map.of("accepted", true);
                        }
                        case "/void-completion" -> {
                            if (!state.completed || state.completion == null) throw new IllegalStateException("void requires real completion");
                            fixture.voidOwnerTradeBridge(UUID.fromString(registration.path("signingId").asText()),
                                    UUID.fromString(state.completion.path("completionId").asText()));
                            yield Map.of("accepted", true);
                        }
                        case "/candidates" -> provider.marketingCandidates(fixture.json.treeToValue(body.path("request"),
                                RagContextAuthorizedMarketingCandidatesRequest.class),
                                fixture.json.treeToValue(body.path("envelope"), RagAuthEnvelope.class));
                        case "/check" -> provider.checkMarketingCandidate(fixture.json.treeToValue(body.path("request"),
                                RagContextAuthorizedMarketingCandidateCheckRequest.class),
                                fixture.json.treeToValue(body.path("envelope"), RagAuthEnvelope.class));
                        case "/case-alternatives" -> provider.marketingCaseAlternatives(fixture.json.treeToValue(body.path("request"),
                                com.bkanent.common.rag.RagContextAuthorizedMarketingCaseAlternativesRequest.class),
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

    private static final class TradeStage {
        private JsonNode approval;
        private JsonNode firstEvidence;
        private JsonNode supplement;
        private boolean completed;
        private JsonNode completion;
        private boolean paging;
    }
}
