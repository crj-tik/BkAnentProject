package com.bkanent.common.a2a;

import com.alibaba.cloud.ai.a2a.autoconfigure.server.A2aServerHandlerAutoConfiguration;
import com.alibaba.cloud.ai.a2a.core.route.JsonRpcA2aRouterProvider;
import com.alibaba.cloud.ai.a2a.core.server.JsonRpcA2aRequestHandler;
import com.alibaba.cloud.ai.graph.agent.hook.HookPosition;
import com.bkanent.common.authz.AuthzContract;
import com.bkanent.common.skill.core.SkillFileLoader;
import com.bkanent.common.skill.core.SkillRegistry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsExchange;
import com.sun.net.httpserver.HttpsServer;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.KeyStore;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/** Test-runtime-only support for the two official A2A loopback fixture mains. */
public final class LocalDraftProviderFixture {

    private LocalDraftProviderFixture() { }

    public static void main(String[] args) throws Exception {
        if (args.length != 3) throw new IllegalArgumentException("Expected provider, fixture directory and repository root");
        String provider = args[0];
        Path work = Path.of(args[1]).resolve(provider);
        Path root = Path.of(args[2]);
        String audience;
        String configuration;
        String agent = provider;
        switch (provider) {
            case "listing" -> {
                audience = "listing-master-service";
                configuration = "com.bkanent.listing.a2a.LocalDraftListingFixture";
            }
            case "listing-journey" -> {
                audience = "listing-master-service";
                configuration = "com.bkanent.listing.a2a.LocalJourneyListingFixture";
                agent = "listing";
            }
            case "marketing" -> {
                audience = "marketing-content-service";
                configuration = "com.bkanent.marketing.a2a.LocalDraftMarketingFixture";
            }
            case "marketing-journey" -> {
                audience = "marketing-content-service";
                configuration = "com.bkanent.marketing.a2a.LocalJourneyMarketingFixture";
                agent = "marketing";
            }
            case "marketing-journey-mq" -> {
                audience = "marketing-content-service";
                configuration = "com.bkanent.marketing.a2a.LocalJourneyMarketingMqFixture";
                agent = "marketing";
            }
            case "publication" -> {
                audience = "marketing-content-service";
                configuration = "com.bkanent.marketing.a2a.LocalPublicationMarketingFixture";
                agent = "marketing";
            }
            case "publication-mq" -> {
                audience = "marketing-content-service";
                configuration = "com.bkanent.marketing.campaign.LocalPublicationMqFixture";
                agent = "marketing";
            }
            default -> throw new IllegalArgumentException("Unknown rehearsal provider");
        }
        var mapper = new ObjectMapper();
        context(work.getParent(), audience, agent, mapper)
                .withUserConfiguration(DurableAuthorization.class, Class.forName(configuration))
                .withBean("rehearsalWork", Path.class, () -> work)
                .withBean("rehearsalRoot", Path.class, () -> root)
                .run(context -> {
                    if (context.getStartupFailure() != null) throw new IllegalStateException(context.getStartupFailure());
                    String evidenceBean = switch (provider) {
                        case "publication", "publication-mq" -> "publicationEvidence";
                        case "marketing-journey", "marketing-journey-mq" -> "journeyMarketingEvidence";
                        default -> "rehearsalEvidence";
                    };
                    var evidence = context.getBean(evidenceBean, Supplier.class);
                    var beforeRequest = context.containsBean("rehearsalBeforeRequest")
                            ? context.getBean("rehearsalBeforeRequest", Runnable.class) : (Runnable) () -> { };
                    serve(context.getBean(JsonRpcA2aRequestHandler.class), mapper, work.getParent().resolve("server.p12"),
                            work, beforeRequest, () -> (JsonNode) evidence.get(), provider,
                            context.containsBean("rehearsalDraftReads") ? context.getBean("rehearsalDraftReads", MockMvc.class) : null);
                });
    }

    @Configuration(proxyBeanMethods = false)
    static class DurableAuthorization {
        @Bean
        A2aTaskAuthorizationStore rehearsalAuthorizationStore(JdbcTemplate jdbc) {
            return createAuthorizationStore(jdbc);
        }
    }

    private static A2aTaskAuthorizationStore createAuthorizationStore(JdbcTemplate jdbc) {
        if (Boolean.TRUE.equals(jdbc.execute((org.springframework.jdbc.core.ConnectionCallback<Boolean>) connection ->
                "MySQL".equals(connection.getMetaData().getDatabaseProductName())))) {
            // 原生夹具严格使用受管权限表，不由测试应用创建。
            return new JdbcA2aTaskAuthorizationStore(jdbc);
        }
        // The JDBC store is the production implementation; only the DDL is adapted to H2 syntax.
        jdbc.execute("CREATE TABLE a2a_request_nonce (nonce CHAR(43) PRIMARY KEY, expires_at BIGINT NOT NULL)");
        jdbc.execute("CREATE TABLE a2a_task_owner (task_id VARCHAR(128) PRIMARY KEY, actor_id BIGINT NOT NULL, "
                + "caller_service VARCHAR(96) NOT NULL, context_id VARCHAR(128), run_id VARCHAR(128) NOT NULL, "
                + "session_id VARCHAR(128) NOT NULL)");
        jdbc.execute("CREATE TABLE a2a_task_execution_reservation (task_id VARCHAR(128) PRIMARY KEY, "
                + "actor_id BIGINT NOT NULL, request_nonce CHAR(43) NOT NULL UNIQUE, reserved_until BIGINT NOT NULL)");
        return new JdbcA2aTaskAuthorizationStore(jdbc);
    }

    private static ApplicationContextRunner context(Path credentials, String audience, String provider,
                                                     ObjectMapper json) throws IOException {
        var model = mock(ChatModel.class);
        org.mockito.Mockito.doThrow(new AssertionError("Structured rehearsal called the model"))
                .when(model).call(org.mockito.ArgumentMatchers.any(Prompt.class));
        org.mockito.Mockito.doThrow(new AssertionError("Structured rehearsal streamed from the model"))
                .when(model).stream(org.mockito.ArgumentMatchers.any(Prompt.class));
        var memory = mock(A2aMemoryHookFactory.class);
        var hook = mock(A2aMemoryAgentHook.class);
        when(hook.getHookPositions()).thenReturn(new HookPosition[0]);
        when(memory.create(audience, provider, provider + "-agent", model)).thenReturn(hook);
        var loader = mock(SkillFileLoader.class);
        when(loader.loadAll()).thenReturn(List.of());
        return new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(LiveSkillAgentCardAutoConfiguration.class,
                        A2aServerHandlerAutoConfiguration.class))
                .withBean(ObjectMapper.class, () -> json)
                .withBean(ChatModel.class, () -> model)
                .withBean(SkillRegistry.class, () -> new SkillRegistry(loader, ""))
                .withBean(A2aMemoryHookFactory.class, () -> memory)
                .withPropertyValues("spring.application.name=" + audience, "server.address=127.0.0.1", "server.port=443",
                        "agent.a2a.authorization.enabled=true",
                        "agent.a2a.authorization.authority-public-keys[fixture-auth]="
                                + Files.readString(credentials.resolve("authority.pub")),
                        "agent.a2a.authorization.trusted-caller-public-keys[fixture-agent]="
                                + Files.readString(credentials.resolve("caller.pub")));
    }

    /** Binds only an OS-selected IPv4 loopback port with fixed rehearsal-only routes and no forwarding. */
    private static void serve(JsonRpcA2aRequestHandler handler, ObjectMapper mapper, Path tlsStore, Path work,
                             Runnable beforeRequest, Supplier<JsonNode> evidence, String provider, MockMvc draftReads) throws Exception {
        MockMvc router = MockMvcBuilders.routerFunctions(new JsonRpcA2aRouterProvider().getRouter(handler)).build();
        var server = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            server.setHttpsConfigurator(new HttpsConfigurator(serverTls(tlsStore)));
            server.createContext("/a2a", raw -> handle((HttpsExchange) raw, router, mapper, work, beforeRequest,
                    evidence, provider));
            if (draftReads != null) {
                server.createContext("/marketing/draft-images/drafts/", raw ->
                        selectionUpdate((HttpsExchange) raw, draftReads, beforeRequest, work, evidence));
            }
            server.start();
            publish(work.resolve("ready"), Integer.toString(server.getAddress().getPort()));
            new CountDownLatch(1).await(150, TimeUnit.SECONDS);
        } finally {
            server.stop(0);
        }
    }

    private static void handle(HttpsExchange http, MockMvc router, ObjectMapper mapper, Path work,
                               Runnable beforeRequest, Supplier<JsonNode> evidence, String provider) throws IOException {
        try {
            if (!"POST".equals(http.getRequestMethod()) || !"/a2a".equals(http.getRequestURI().toASCIIString())) {
                http.sendResponseHeaders(404, -1);
                return;
            }
            byte[] body = http.getRequestBody().readNBytes(AuthzContract.MAX_BODY_BYTES + 1);
            if (body.length > AuthzContract.MAX_BODY_BYTES) {
                http.sendResponseHeaders(413, -1);
                return;
            }
            try {
                beforeRequest.run();
                var req = post("/a2a").contentType(MediaType.APPLICATION_JSON)
                        .characterEncoding(java.nio.charset.StandardCharsets.UTF_8).content(body);
                for (String name : List.of(BeaconA2aHttpClient.AUTHORIZATION_HEADER,
                        BeaconA2aHttpClient.BEACON_HEADER, BeaconA2aHttpClient.BINDING_HEADER)) {
                    var values = http.getRequestHeaders().get(name);
                    if (values != null) req.header(name, values.toArray());
                }
                var response = router.perform(req).andReturn().getResponse();
                byte[] result = response.getContentAsByteArray();
                JsonNode wire = mapper.readTree(result);
                publish(work.resolve("evidence.json"), evidence.get().toString());
                if (dropResponse(provider, work, wire.at("/result/artifacts/0/parts/0/data"))) {
                    // Persisted effects remain; a valid HTTP status without a body cannot become a workflow result.
                    http.sendResponseHeaders(503, -1);
                    return;
                }
                http.getResponseHeaders().set("Content-Type", MediaType.APPLICATION_JSON_VALUE);
                http.sendResponseHeaders(response.getStatus(), result.length);
                http.getResponseBody().write(result);
            } catch (Exception failure) {
                // Provider startup/fixture failures are visible to the test without copying wire bodies or headers.
                publish(work.resolve("error"), failure.getClass().getName());
                http.sendResponseHeaders(500, -1);
            }
        } finally {
            http.close();
        }
    }

    private static void selectionUpdate(HttpsExchange http, MockMvc reads, Runnable beforeRequest, Path work,
                                        Supplier<JsonNode> evidence) throws IOException {
        try {
            var target = http.getRequestURI();
            if (!"GET".equals(http.getRequestMethod()) || !target.getPath().matches(
                    "/marketing/draft-images/drafts/mwd-[a-f0-9-]{36}/selection-update")) {
                http.sendResponseHeaders(404, -1);
                return;
            }
            beforeRequest.run();
            var request = org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(target);
            for (var name : List.of("Authorization", com.bkanent.common.authz.AuthzTransportHeaders.REQUEST_BINDING_HEADER,
                    com.bkanent.common.authz.AuthzTransportHeaders.RESPONSE_HEADER)) {
                var values = http.getRequestHeaders().get(name);
                if (values != null) request.header(name, values.toArray());
            }
            var result = reads.perform(request).andReturn().getResponse();
            publish(work.resolve("evidence.json"), evidence.get().toString());
            var bytes = result.getContentAsByteArray();
            if (result.getContentType() != null) http.getResponseHeaders().set("Content-Type", result.getContentType());
            if (result.getHeader("Cache-Control") != null) {
                http.getResponseHeaders().set("Cache-Control", result.getHeader("Cache-Control"));
            }
            http.sendResponseHeaders(result.getStatus(), bytes.length == 0 ? -1 : bytes.length);
            if (bytes.length != 0) http.getResponseBody().write(bytes);
        } catch (Exception failure) {
            http.sendResponseHeaders(500, -1);
            throw new IOException("Local Marketing GET fixture failed", failure);
        } finally {
            http.close();
        }
    }

    private static boolean dropResponse(String provider, Path work, JsonNode result) throws IOException {
        if (!"SUCCEEDED".equals(result.path("status").asText())) return false;
        String action = result.path("action").asText();
        return switch (provider) {
            case "marketing" -> "marketing.draft.save".equals(action)
                    && Files.deleteIfExists(work.resolve("drop-save-response"));
            case "publication", "publication-mq" -> "marketing.publish.prepare".equals(action)
                    && result.path("payload").hasNonNull("attemptId")
                    && Files.deleteIfExists(work.resolve("drop-delivery-response"));
            default -> false;
        };
    }

    private static SSLContext serverTls(Path path) throws Exception {
        char[] secret = java.util.Objects.requireNonNull(System.getenv("LOCAL_DRAFT_TLS_SECRET")).toCharArray();
        try {
            var store = KeyStore.getInstance("PKCS12");
            try (var in = Files.newInputStream(path)) {
                store.load(in, secret);
            }
            var managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            managers.init(store, secret);
            var tls = SSLContext.getInstance("TLS");
            tls.init(managers.getKeyManagers(), null, null);
            return tls;
        } finally {
            java.util.Arrays.fill(secret, '\0');
        }
    }

    private static void publish(Path path, String value) throws IOException {
        Path staging = path.resolveSibling(path.getFileName() + ".tmp");
        Files.writeString(staging, value);
        Files.move(staging, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

}
