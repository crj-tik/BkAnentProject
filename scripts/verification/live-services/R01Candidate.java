package verify;

import com.bkanent.common.rag.*;
import com.bkanent.rag.RagApplication;
import com.bkanent.rag.config.ManagedRagSpaceRegistry;
import com.bkanent.rag.index.RagIndexWorker;
import com.bkanent.rag.retrieval.RagMemoryCandidateAuthorizer;
import com.bkanent.rag.retrieval.RagRetrievalService;
import com.bkanent.rag.rpc.MemoryRagRetrievalRpcServiceImpl;
import com.bkanent.rag.rpc.RagIndexRpcServiceImpl;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.annotation.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.client.RestClient;

import java.io.*;
import java.nio.file.*;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/** 独立候选启动器。复用候选服务装配、账本与签名校验，真实回调只附加计数。 */
@Configuration(proxyBeanMethods = false)
public class R01Candidate {
    static final String SPACE = "memory.v2.preference-history.marketing.marketing-agent";
    static final String ORIGIN = "https://cn-beijing.maas.qianwenaiapi.com";
    static final ObjectMapper JSON = new ObjectMapper().registerModule(new JavaTimeModule());
    static final PrintStream OUT = System.out;
    static final Set<String> CALLS = new LinkedHashSet<>();
    static final String PROBE = "RAG synthetic listing diagnostic";
    static final List<String> DOCS = List.of("RAG synthetic document a", "RAG synthetic document b");
    static final Map<String, Integer> CALLBACKS = new HashMap<>();
    static String phase = "BOOT";
    static RagIndexEvent event;
    static volatile boolean enabled;

    static void check(boolean ok) {
        if (!ok) throw new IllegalStateException(phase);
    }

    static void note(String message) {
        OUT.println("R01 " + message);
        OUT.flush();
    }

    static String digest(byte[] data) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data)); }
        catch (Exception e) { throw new IllegalStateException(); }
    }

    // 三种固定请求各允许一次。先占位后派发，失败不退款，不许把被拒文档送到重排端。
    static synchronized String reserve(String url, byte[] bytes) throws IOException {
        check(enabled && CALLS.size() < 3);
        var body = JSON.readTree(bytes);
        String tag;
        if (url.equals(ORIGIN + "/compatible-mode/v1/embeddings")) {
            check(body.size() == 4 && body.path("model").asText().equals("qwen3.7-text-embedding")
                    && body.path("dimensions").asInt() == 2560 && body.path("encoding_format").asText().equals("base64"));
            var input = body.required("input");
            if (input.equals(JSON.valueToTree(List.of(PROBE, DOCS.get(0), DOCS.get(1))))) tag = "PROBE_VECTOR";
            else {
                check(input.equals(JSON.valueToTree(List.of(event.document().content()))));
                tag = "DOCUMENT";
            }
        } else {
            check(url.equals(ORIGIN + "/compatible-api/v1/reranks") && body.size() == 5
                    && body.path("model").asText().equals("qwen3.7-text-rerank")
                    && body.path("query").asText().equals(PROBE) && body.path("documents").equals(JSON.valueToTree(DOCS))
                    && body.path("top_n").asInt() == 2 && !body.path("return_documents").asBoolean(true));
            tag = "PROBE_RANK";
        }
        check(CALLS.add(tag));
        note("SEND " + tag + " " + digest(bytes));
        return tag;
    }

    @Bean
    static BeanPostProcessor budget() {
        return new BeanPostProcessor() {
            @Override public Object postProcessAfterInitialization(Object bean, String name) {
                if (bean instanceof RestClient.Builder client && name.equals("ragProtectedRestClientBuilder")) {
                    client.requestInterceptor((request, body, next) -> {
                        String tag = reserve(request.getURI().toString(), body);
                        var reply = next.execute(request, body);
                        var id = reply.getHeaders().getFirst("X-Request-ID");
                        note("REPLY " + tag + " " + reply.getStatusCode().value() + " "
                                + (id == null ? "ABSENT" : digest(id.getBytes(UTF_8))));
                        return reply;
                    });
                }
                return bean;
            }
        };
    }

    @Bean @Primary
    RagRetrievalService.CandidateAuthorizer audit(RagMemoryCandidateAuthorizer actual) {
        return (request, scope) -> {
            String id = request.search().requestId();
            check(request.candidates().size() == 1 && id.equals(scope.requestId()));
            var candidate = request.candidates().get(0);
            check(candidate.documentId().equals(event.documentId()) && candidate.contentHash().equals(event.contentHash())
                    && candidate.projectionVersion() == event.revision() && candidate.sourceId().equals(event.document().sourceId())
                    && candidate.schemaVersion().equals(event.schemaVersion()) && !CALLBACKS.containsKey(id));
            var accepted = actual.authorize(request, scope);
            CALLBACKS.put(id, accepted.size());
            note("CALLBACK " + id + " " + accepted.size() + " " + candidate.contentHash());
            return accepted;
        };
    }

    static byte[] secret() { return System.getenv("MEMORY_RAG_RPC_SECRET").getBytes(UTF_8); }

    static RagAuthEnvelope sign(String id, Object request, RagOperation operation) {
        long now = Instant.now().getEpochSecond();
        return RagRequestSigner.sign(new RagAuthEnvelope(1, "memory-current", "rag-service", "memory-service", operation,
                id, RagCanonicalHash.requestHash(request), RagActorMode.SERVICE, "memory-service", now, now + 60,
                null, null), secret());
    }

    static void search(MemoryRagRetrievalRpcServiceImpl rpc, String owner, String kind) {
        phase = kind;
        boolean withdrawn = kind.equals("WITHDRAWN");
        boolean current = kind.equals("CURRENT");
        var id = UUID.randomUUID().toString();
        var query = new RagSearchRequest(1, id, SPACE, "budget", List.of(),
                new RagRecallOptions(false, RagRecallMode.KEYWORD, 5, null),
                null, withdrawn, withdrawn ? 5 : null, 5, RagFailurePolicy.STRICT).normalized();
        long now = Instant.now().getEpochSecond();
        var scope = MemoryRagScopeSigner.sign(new MemoryRagAuthorizationScope(1, "memory-current", "memory-service",
                owner, "marketing", "marketing-agent", "c-" + event.eventId(), null,
                MemoryRagRecordType.PREFERENCE_HISTORY, SPACE, id, RagCanonicalHash.requestHash(query),
                List.of(), "preference-history-search", now, now + 30, null), secret());
        var response = rpc.search(query, sign(id, query, RagOperation.MEMORY_SEARCH), scope);
        int fused = response.stageStats().stream().filter(s -> s.stage() == RagStage.FUSION)
                .findFirst().orElseThrow().candidateCount();
        int allowed = CALLBACKS.getOrDefault(id, -1);
        note("RESULT " + kind + " " + id + " " + fused + " " + allowed + " " + response.candidates().size());
        check(response.requestId().equals(id) && response.spaceId().equals(SPACE)
                && !response.degraded() && response.failedStages().isEmpty()
                && response.stageStats().stream().noneMatch(s -> s.stage() == RagStage.RERANK || s.stage() == RagStage.VECTOR)
                && fused == (current || withdrawn ? 1 : 0) && allowed == (current ? 1 : withdrawn ? 0 : -1)
                && response.candidates().size() == (current ? 1 : 0));
        if (current) check(response.candidates().get(0).documentId().equals(event.documentId()));
    }

    // 过期范围必须经真实远程验签后被拒，提前发现错误路由，不能作为自动回调证据。
    static void route(RagMemoryCandidateAuthorizer actual) {
        phase = "ROUTE";
        var query = new RagSearchRequest(1, UUID.randomUUID().toString(), SPACE, "budget", List.of(),
                new RagRecallOptions(false, RagRecallMode.KEYWORD, 5, null), null, false, null,
                5, RagFailurePolicy.STRICT).normalized();
        long now = Instant.now().getEpochSecond();
        var scope = MemoryRagScopeSigner.sign(new MemoryRagAuthorizationScope(1, "memory-current", "memory-service",
                "t05-" + event.eventId(), "marketing", "marketing-agent", "c-" + event.eventId(), null,
                MemoryRagRecordType.PREFERENCE_HISTORY, SPACE, query.requestId(), RagCanonicalHash.requestHash(query),
                List.of(), "preference-history-search", now - 40, now - 10, null), secret());
        var ref = new RagCandidateReference(event.documentId(), event.document().sourceType(),
                event.document().sourceId(), event.revision(), event.schemaVersion(), event.contentHash());
        try {
            actual.authorize(new RagCandidateAuthorizationRequest(1, query, List.of(ref)), scope);
            throw new IllegalStateException();
        } catch (RagException failure) {
            if (failure.code() != RagErrorCode.AUTHENTICATION_FAILED) throw failure;
        }
    }

    static void run() throws Exception {
        event = JSON.readValue(Files.readAllBytes(Path.of("event.json")), RagIndexEvent.class);
        check(event.spaceId().equals(SPACE) && event.revision() == 1 && event.operation() == RagIndexOperation.UPSERT
                && event.contentHash().equals(RagCanonicalHash.documentHash(event.operation(), event.document())));
        try (var app = new SpringApplicationBuilder(RagApplication.class, R01Candidate.class)
                .web(WebApplicationType.NONE).run("--spring.config.location=file:./live.yml")) {
            phase = "PLAN";
            var registry = app.getBean(ManagedRagSpaceRegistry.class);
            var space = registry.require(SPACE);
            check(space.candidateAuthorizationRequired() && space.vectorSchema().dimension() == 2560
                    && space.vectorSchema().collection().equals(System.getenv("EXPECTED_TARGET"))
                    && space.elasticsearchIndex().equals(space.vectorSchema().collection()));
            var jdbc = app.getBean(JdbcTemplate.class);
            check(jdbc.queryForObject("SELECT COUNT(*) FROM rag_document_state", Integer.class) == 0);
            var rpc = app.getBean(MemoryRagRetrievalRpcServiceImpl.class);
            route(app.getBean(RagMemoryCandidateAuthorizer.class));
            note("READY");
            if (!"1".equals(System.getenv("LIVE_CALLBACK"))) return;
            phase = "PROVISION";
            enabled = true;
            var inspection = registry.provision(new RagProvisionRequest(1, UUID.randomUUID().toString(), SPACE,
                    event.schemaVersion(), 2560));
            for (var failure : inspection.failedStages()) note("FAILED " + failure.stage() + " " + failure.code());
            check(inspection.ready() && CALLS.size() == 2);
            phase = "INDEX";
            app.getBean(RagIndexRpcServiceImpl.class).submit(event, sign(event.requestId(), event, RagOperation.SUBMIT));
            app.getBean(RagIndexWorker.class).apply(SPACE, event.documentId());
            enabled = false;
            var status = jdbc.queryForMap("SELECT state,keyword_applied_revision,vector_applied_revision,"
                    + "keyword_error,vector_error,listing_vector_sha256 FROM rag_document_state WHERE space_id=? AND document_id=?",
                    SPACE, event.documentId());
            note("INDEX " + status.get("state") + " " + status.get("keyword_error") + " " + status.get("vector_error"));
            check(CALLS.size() == 3 && "APPLIED".equals(status.get("state"))
                    && Long.valueOf(1).equals(status.get("keyword_applied_revision"))
                    && Long.valueOf(1).equals(status.get("vector_applied_revision")));
            String vector = (String) status.get("listing_vector_sha256");
            check(vector != null && vector.matches("[0-9a-f]{64}"));
            note("VECTOR " + vector);
            phase = "REFRESH";
            app.getBean(org.springframework.data.elasticsearch.core.ElasticsearchOperations.class)
                    .indexOps(org.springframework.data.elasticsearch.core.mapping.IndexCoordinates.of(space.elasticsearchIndex())).refresh();
            String owner = "t05-" + event.eventId();
            search(rpc, owner, "CURRENT");
            search(rpc, "other-" + event.eventId(), "OTHER");
            note("WAIT_CLEAN");
            for (int i = 0; i < 200 && !Files.exists(Path.of("cleaned")); i++) Thread.sleep(100);
            check(Files.readString(Path.of("cleaned")).equals(event.eventId()));
            search(rpc, owner, "WITHDRAWN");
            check(CALLBACKS.size() == 2 && CALLS.size() == 3);
            note("VERIFIED");
        }
    }

    public static void main(String[] args) {
        System.setOut(new PrintStream(OutputStream.nullOutputStream()));
        System.setErr(System.out);
        try {
            run();
            System.exit(0);
        } catch (Throwable error) {
            note("ERROR " + phase);
            for (Throwable current = error; current != null; current = current.getCause()) {
                note("CAUSE " + current.getClass().getSimpleName()
                        + (current instanceof RagException e ? " " + e.code() + " " + e.field() : ""));
            }
            System.exit(1);
        }
    }
}
