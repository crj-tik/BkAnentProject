package verify;

import com.bkanent.common.rag.*;
import com.bkanent.common.rpc.MemoryRagRetrievalRpcService;
import com.bkanent.common.rpc.RagIndexAuthorizationRpcService;
import com.bkanent.rag.index.IndexDocument;
import com.bkanent.rag.index.MemoryIndexPermit;
import com.bkanent.rag.storage.ElasticsearchProjectionStore;
import com.bkanent.rag.storage.SpringAiMilvusDocumentStore;
import com.bkanent.rag.RagApplication;
import com.bkanent.rag.config.ManagedRagSpaceRegistry;
import com.bkanent.rag.index.RagIndexWorker;
import com.bkanent.rag.retrieval.*;
import com.bkanent.rag.rpc.*;
import org.apache.dubbo.config.*;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.annotation.*;
import org.springframework.http.*;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.client.RestClient;
import java.io.*;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import static java.nio.charset.StandardCharsets.UTF_8;
import static verify.R01Candidate.*;

/** 固定双样本。只在 r01 工作台短暂导出 Memory 专用检索，不注册新的常驻提供者。 */
@Configuration(proxyBeanMethods = false)
public class R01Pool {
    static RagIndexEvent second;
    static final AtomicBoolean ticket = new AtomicBoolean();
    static volatile String trace;
    static volatile boolean ranked, failed, returned, queried;
    static volatile String permitted;
    static int physical;
    static final Set<String> issued = new HashSet<>();

    // 只在临时探针进程包裹原始 Dubbo 引用。请求、响应和异常均原样传递。
    static void observeIndex(MemoryIndexPermit permit) throws Exception {
        var field = MemoryIndexPermit.class.getDeclaredField("memory");
        field.setAccessible(true);
        var remote = (RagIndexAuthorizationRpcService) field.get(permit);
        check(remote != null);
        field.set(permit, (RagIndexAuthorizationRpcService) (req, auth) -> {
            check(issued.add(req.requestId()) && Set.of(ref(event), ref(second)).contains(req.reference()));
            long start = System.nanoTime();
            String key = req.requestId() + " " + req.reference().contentHash() + " " + req.target();
            try {
                var receipt = remote.authorizeIndex(req, auth);
                note("ISSUE " + key + " " + (System.nanoTime() - start));
                return receipt;
            } catch (RagException e) {
                note("DENY " + key + " " + (System.nanoTime() - start) + " " + e.code());
                throw e;
            }
        });
    }

    static void rejectReplay(org.springframework.context.ApplicationContext app, RagIndexEvent e) {
        int calls = physical;
        var replay = new IndexDocument(e, "");
        for (var store : List.<com.bkanent.rag.index.IndexSink>of(app.getBean(ElasticsearchProjectionStore.class),
                app.getBean(SpringAiMilvusDocumentStore.class))) {
            try {
                store.upsert(replay);
                throw new IllegalStateException("已撤回的事件不得重放");
            } catch (RagException denied) {
                check(denied.code() == RagErrorCode.FORBIDDEN && physical == calls && !failed);
            }
        }
    }

    // 与房源联调共用请求格式、白名单和数值校验口径。建索引前也必须对本次正文取得真实许可。
    static synchronized ClientHttpResponse send(org.springframework.http.HttpRequest request, byte[] body,
            org.springframework.http.client.ClientHttpRequestExecution next) throws IOException {
        try {
            check(enabled && !failed && physical < 32 && Instant.now().getEpochSecond() < Long.parseLong(System.getenv("T05_DEADLINE")));
            var input = JSON.readTree(body);
            String type = R01Live.permit(request.getURI().toString(), input);
            if ("DOCUMENT".equals(type)) {
                check(input.required("input").get(0).asText().equals(permitted));
                permitted = null;
            } else if ("QUERY".equals(type)) {
                check(trace != null && !queried && input.required("input").get(0).asText().equals("budget"));
                queried = true;
            } else if ("RANK".equals(type)) {
                check(queried && !ranked && phase.startsWith("PARTIAL") && permitted != null
                        && input.required("documents").equals(JSON.valueToTree(List.of(permitted))));
                ranked = true;
                permitted = null;
            }
            int n = ++physical;
            String sha = digest(body);
            note("SEND " + n + " " + type + " " + sha + " " + body.length + " " + trace);
            long start = System.nanoTime();
            try (var reply = next.execute(request, body)) {
                var raw = reply.getBody().readNBytes(16777217);
                var ref = reply.getHeaders().getFirst("X-Request-ID");
                var status = reply.getStatusCode();
                var headers = reply.getHeaders();
                note("REPLY " + n + " " + status.value() + " " + raw.length + " " + (System.nanoTime()-start)
                        + " " + (ref == null ? "ABSENT" : digest(ref.getBytes(UTF_8))));
                check(ref != null && status.value() == 200 && raw.length <= 16777216);
                boolean rank = input.has("documents");
                var entries = JSON.readTree(raw).required(rank ? "results" : "data");
                Map<Integer,String> values = new TreeMap<>();
                for (var entry : entries) {
                    int index = entry.required("index").intValue();
                    String value = rank ? Double.toHexString(entry.required("relevance_score").doubleValue())
                            : digest(Base64.getDecoder().decode(entry.required("embedding").asText()));
                    check(index >= 0 && index < entries.size() && values.put(index, value) == null);
                    note("VALUE " + n + " " + index + " " + value);
                }
                check(values.size() == input.required(rank ? "documents" : "input").size());
                String prior = R01Live.SEEN.putIfAbsent(sha, values.toString());
                check(prior == null || prior.equals(values.toString()));
                return new ClientHttpResponse() {
                    public HttpStatusCode getStatusCode() { return status; }
                    public String getStatusText() { return "OK"; }
                    public HttpHeaders getHeaders() { return headers; }
                    public InputStream getBody() { return new ByteArrayInputStream(raw); }
                    public void close() { }
                };
            }
        } catch (IOException | RuntimeException error) {
            failed = true;
            note("STOP " + physical);
            throw error;
        }
    }

    @Bean
    static BeanPostProcessor guard() {
        return new BeanPostProcessor() {
            public Object postProcessAfterInitialization(Object bean, String name) {
                if (bean instanceof RestClient.Builder client && name.equals("ragProtectedRestClientBuilder"))
                    client.requestInterceptor(R01Pool::send);
                return bean;
            }
        };
    }

    static RagCandidateReference ref(RagIndexEvent e) {
        return new RagCandidateReference(e.documentId(), e.document().sourceType(), e.document().sourceId(),
                e.revision(), e.schemaVersion(), e.contentHash());
    }

    @Bean @Primary
    RagRetrievalService.CandidateAuthorizer observe(RagMemoryCandidateAuthorizer actual) {
        return (request, scope) -> {
            String id = request.search().requestId();
            check(id.equals(trace) && id.equals(scope.requestId()) && request.candidates().size() == 2
                    && Set.copyOf(request.candidates()).equals(Set.of(ref(event), ref(second))) && !CALLBACKS.containsKey(id));
            var accepted = actual.authorize(request, scope);
            note("CALLBACK " + id + " 2 " + accepted.size());
            check(accepted.equals(phase.startsWith("EMPTY") ? Set.of() : Set.of(event.documentId())));
            CALLBACKS.put(id, accepted.size());
            // 故障只作用于受控请求，保留真正回查的记录，再模拟响应丢失和池外编号。
            if (phase.startsWith("DOWN")) throw new IllegalStateException("联调许可响应丢失");
            if (phase.startsWith("OUTSIDE")) return Set.of("outside-" + event.eventId());
            if (!accepted.isEmpty()) permitted = event.document().content();
            return accepted;
        };
    }

    static void beforeIndex(RagMemoryCandidateAuthorizer actual, RagIndexEvent e) {
        var id = UUID.randomUUID().toString();
        var q = new RagSearchRequest(1, id, SPACE, "budget", List.of(), new RagRecallOptions(false,
                RagRecallMode.KEYWORD, 5, null), null, false, null, 5, RagFailurePolicy.STRICT).normalized();
        long now = Instant.now().getEpochSecond();
        var scope = MemoryRagScopeSigner.sign(new MemoryRagAuthorizationScope(1, "memory-current", "memory-service",
                "t05-" + event.eventId(), "marketing", "marketing-agent", "c-" + event.eventId(), null,
                MemoryRagRecordType.PREFERENCE_HISTORY, SPACE, id, RagCanonicalHash.requestHash(q), List.of(),
                "preference-history-search", now, now + 30, null), secret());
        var approved = actual.authorize(new RagCandidateAuthorizationRequest(1, q, List.of(ref(e))), scope);
        check(approved.equals(Set.of(e.documentId())));
        note("APPROVED " + id + " " + e.contentHash());
        permitted = e.document().content();
    }

    static RagSearchResponse receive(MemoryRagRetrievalRpcServiceImpl rpc, RagSearchRequest request,
                                     RagAuthEnvelope auth, MemoryRagAuthorizationScope scope) {
        check(phase.endsWith("_" + request.failurePolicy()) && scope.ownerId().equals("t05-" + event.eventId())
                && request.spaceId().equals(SPACE) && request.semanticRerank() && request.query().equals("budget")
                && request.recall().hybrid() && ticket.compareAndSet(true, false));
        trace = request.requestId();
        boolean error = phase.startsWith("DOWN") || phase.startsWith("OUTSIDE");
        note("BEGIN " + phase + " " + trace);
        try {
            var response = rpc.search(request, auth, scope);
            int count = response.candidates().size();
            for (var stat : response.stageStats())
                note("STAGE " + trace + " " + stat.stage() + " " + stat.candidateCount() + " " + stat.elapsedMillis());
            check(!error && !response.degraded() && response.failedStages().isEmpty() && queried && !failed
                    && CALLBACKS.get(trace) == count && ranked == (count == 1));
            if (count == 1) check(event.documentId().equals(response.candidates().get(0).documentId()));
            note("RESULT " + phase + " " + trace + " " + count);
            returned = true;
            return response;
        } catch (RagException failure) {
            note("REJECT " + phase + " " + trace + " " + failure.code());
            returned = error && queried && !failed && !ranked && CALLBACKS.containsKey(trace)
                    && failure.code() == RagErrorCode.DEPENDENCY_UNAVAILABLE;
            throw failure;
        }
    }

    static void waitFor(String step) throws Exception {
        var file = Path.of(step);
        note("WAIT " + step);
        for (int i = 0; i < 500 && !Files.exists(file); i++) Thread.sleep(100);
        check(Files.readString(file).equals(event.eventId()));
    }

    static void runPool() throws Exception {
        var data = JSON.readTree(Files.readAllBytes(Path.of("event.json")));
        event = JSON.treeToValue(data.get(0), RagIndexEvent.class);
        second = JSON.treeToValue(data.get(1), RagIndexEvent.class);
        for (var e : List.of(event, second)) {
            check(SPACE.equals(e.spaceId()) && e.revision() == 1 && e.operation() == RagIndexOperation.UPSERT
                    && e.contentHash().equals(RagCanonicalHash.documentHash(e.operation(), e.document())));
            R01Live.DOCS.add(e.document().content());
        }
        check(R01Live.DOCS.size() == 2);
        R01Live.QUERIES.add("budget");
        JSON.readTree(System.getenv("T05_PRIOR")).fields().forEachRemaining(v -> R01Live.SEEN.put(v.getKey(),v.getValue().asText()));
        try (var app = new SpringApplicationBuilder(RagApplication.class, R01Pool.class)
                .web(WebApplicationType.NONE).run("--spring.config.location=file:./live.yml")) {
            var registry = app.getBean(ManagedRagSpaceRegistry.class);
            var space = registry.require(SPACE);
            var jdbc = app.getBean(JdbcTemplate.class);
            check(space.candidateAuthorizationRequired() && space.vectorSchema().dimension() == 2560
                    && space.vectorSchema().collection().equals(System.getenv("EXPECTED_TARGET"))
                    && space.elasticsearchIndex().equals(space.vectorSchema().collection())
                    && jdbc.queryForObject("SELECT COUNT(*) FROM rag_document_state", Integer.class) == 0);
            var rpc = app.getBean(MemoryRagRetrievalRpcServiceImpl.class);
            var actual = app.getBean(RagMemoryCandidateAuthorizer.class);
            observeIndex(app.getBean(MemoryIndexPermit.class));
            phase = "ROUTE";
            route(actual);
            var service = new ServiceConfig<MemoryRagRetrievalRpcService>();
            service.setInterface(MemoryRagRetrievalRpcService.class);
            service.setRef((request, auth, scope) -> receive(rpc, request, auth, scope));
            service.setRegistry(new RegistryConfig("N/A"));
            service.setRegister(false);
            service.setExport(true);
            var protocol = new ProtocolConfig("dubbo", 20998);
            protocol.setSerialization("fastjson2ctor");
            protocol.setPreferSerialization("fastjson2ctor,fastjson2");
            service.setProtocol(protocol);
            service.export();
            check(service.isExported());
            note("READY");
            try {
                phase = "SOURCE";
                for (var e : List.of(event, second)) beforeIndex(actual, e);
                permitted = null;
                if (!"1".equals(System.getenv("LIVE_CALLBACK"))) return;
                waitFor("JOURNAL");
                phase = "PROVISION";
                enabled = true;
                var result = registry.provision(new RagProvisionRequest(1, UUID.randomUUID().toString(), SPACE, event.schemaVersion(), 2560));
                check(result.ready() && physical == 2);
                waitFor("BOUND");
                phase = "INDEX";
                R01Live.phase = "LOAD";
                for (var e : List.of(event, second)) {
                    beforeIndex(actual, e);
                    app.getBean(RagIndexRpcServiceImpl.class).submit(e, sign(e.requestId(), e, RagOperation.SUBMIT));
                    app.getBean(RagIndexWorker.class).apply(SPACE, e.documentId());
                    var row = jdbc.queryForMap("SELECT state,keyword_applied_revision,vector_applied_revision,listing_vector_sha256 "
                            + "FROM rag_document_state WHERE space_id=? AND document_id=?", SPACE, e.documentId());
                    check(!failed && permitted == null && "APPLIED".equals(row.get("state"))
                            && Long.valueOf(1).equals(row.get("keyword_applied_revision"))
                            && Long.valueOf(1).equals(row.get("vector_applied_revision"))
                            && String.valueOf(row.get("listing_vector_sha256")).matches("[0-9a-f]{64}"));
                    note("INDEX " + e.contentHash() + " " + row.get("listing_vector_sha256"));
                }
                app.getBean(org.springframework.data.elasticsearch.core.ElasticsearchOperations.class)
                        .indexOps(org.springframework.data.elasticsearch.core.mapping.IndexCoordinates.of(space.elasticsearchIndex())).refresh();
                R01Live.phase = "SEARCH";
                waitFor("PARTIAL");
                rejectReplay(app, second);
                for (String mode : List.of("PARTIAL", "DOWN", "OUTSIDE", "EMPTY")) {
                    if (mode.equals("EMPTY")) {
                        waitFor("WITHDRAW");
                        rejectReplay(app, event);
                    }
                    for (String policy : List.of("STRICT", "ALLOW_DEGRADED")) {
                        phase = mode + "_" + policy;
                        trace = permitted = null;
                        queried = ranked = returned = false;
                        ticket.set(true);
                        waitFor(phase);
                        check(!ticket.get() && returned && !failed);
                    }
                }
                check(CALLBACKS.size() == 8 && issued.size() == 8);
                note("VERIFIED");
            } finally {
                enabled = false;
                service.unexport();
            }
        }
    }

    public static void main(String[] args) {
        // 先在原输出流上初始化父工具的白名单回执通道，再屏蔽应用日志。
        note("INIT");
        System.setOut(new PrintStream(OutputStream.nullOutputStream()));
        System.setErr(System.out);
        try {
            runPool();
            System.exit(0);
        } catch (Throwable error) {
            note("ERROR " + phase);
            for (Throwable e = error; e != null; e = e.getCause())
                note("CAUSE " + e.getClass().getSimpleName() + (e instanceof RagException r ? " " + r.code() : ""));
            System.exit(1);
        }
    }
}
