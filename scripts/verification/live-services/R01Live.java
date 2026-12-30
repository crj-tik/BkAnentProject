package verify;

import com.bkanent.common.rag.*;
import com.bkanent.rag.RagApplication;
import com.bkanent.rag.config.ManagedRagSpaceRegistry;
import com.bkanent.rag.index.*;
import com.bkanent.rag.model.ListingModelSwitch;
import com.bkanent.rag.rpc.RagIndexRpcServiceImpl;
import com.bkanent.rag.security.http.RagHttpDeadline;
import com.bkanent.rag.storage.ElasticsearchProjectionStore;
import com.bkanent.rag.storage.SpringAiMilvusDocumentStore;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.client.RestClient;

import java.io.*;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.*;
import java.nio.file.*;
import java.security.MessageDigest;
import java.time.*;
import java.util.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/** 只装在专用候选进程。固定样本和动作，不接受客户端传入正文、账号、过滤或目标地址。 */
public final class R01Live {
    static final Path ROOT = Path.of("/run/t05");
    static final Path LOG = Path.of("/run/t05-log");
    static final String SPACE = "listing.knowledge";
    static final String PROBE = "RAG synthetic listing diagnostic";
    static final String ORIGIN = "https://cn-beijing.maas.qianwenaiapi.com";
    static final List<String> FIXED = List.of("RAG synthetic document a", "RAG synthetic document b");
    static final ObjectMapper JSON = new ObjectMapper().registerModule(new JavaTimeModule());
    static final Set<String> DOCS = new HashSet<>(), QUERIES = new HashSet<>();
    static final Set<String> LAG = new HashSet<>(), STALE = new HashSet<>();
    static final List<RagIndexEvent> EVENTS = new ArrayList<>();
    static final Map<String, String> SEEN = new HashMap<>();
    static ConfigurableApplicationContext app;
    static volatile boolean stopped;
    static String phase = "CLOSED";
    static int used;

    static void check(boolean ok) {
        if (!ok) throw new IllegalStateException("T05");
    }

    static String sha(byte[] input) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(input)); }
        catch (Exception e) { throw new IllegalStateException(); }
    }

    static JsonNode input(String name) throws IOException {
        byte[] bytes = Files.readAllBytes(ROOT.resolve(name + ".json"));
        check(sha(bytes).equals(System.getenv("T05_" + name.toUpperCase(Locale.ROOT))));
        return JSON.readTree(bytes);
    }

    static void fixtures() throws IOException {
        for (JsonNode row : input("events")) {
            var event = JSON.treeToValue(row, RagIndexEvent.class);
            check(SPACE.equals(event.spaceId()) && event.contentHash().equals(
                    RagCanonicalHash.documentHash(event.operation(), event.document())));
            EVENTS.add(event);
            if (event.document() != null) DOCS.add(event.document().content());
        }
        for (JsonNode row : input("routes")) {
            if ("LAG".equals(row.path("state").asText())) LAG.add(row.required("documentId").asText());
            if ("STALE".equals(row.path("state").asText())) STALE.add(row.required("documentId").asText());
        }
        for (JsonNode row : input("queries")) QUERIES.add(row.textValue());
        check(EVENTS.size() == 140 && LAG.size() == 5 && STALE.size() == 5 && !QUERIES.contains(null));
    }

    static synchronized void log(String line) throws IOException {
        Files.writeString(LOG.resolve("calls.log"), System.currentTimeMillis() + " " + line + "\n", UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND, StandardOpenOption.SYNC);
    }

    static void window() {
        check(!stopped && Instant.now().getEpochSecond() < Long.parseLong(System.getenv("T05_DEADLINE"))
                && !Files.exists(LOG.resolve("STOP")));
    }

    static List<String> texts(JsonNode node) {
        check(node.isArray() && !node.isEmpty());
        List<String> values = new ArrayList<>();
        node.forEach(n -> { check(n.isTextual()); values.add(n.textValue()); });
        return values;
    }

    static String permit(String url, JsonNode body) {
        if (url.equals(ORIGIN + "/compatible-mode/v1/embeddings")) {
            var inputs = texts(body.required("input"));
            check(body.size() == 4 && body.required("model").asText().equals("qwen3.7-text-embedding")
                    && body.required("dimensions").asInt() == 2560 && body.required("encoding_format").asText().equals("base64"));
            if (inputs.equals(List.of(PROBE, FIXED.get(0), FIXED.get(1)))) return "PROBE_VECTOR";
            check(inputs.size() == 1);
            if (phase.equals("LOAD") && DOCS.contains(inputs.get(0))) return "DOCUMENT";
            check(phase.equals("SEARCH") && QUERIES.contains(inputs.get(0)));
            return "QUERY";
        }
        var docs = texts(body.required("documents"));
        var query = body.required("query").asText();
        check(url.equals(ORIGIN + "/compatible-api/v1/reranks") && body.size() == 5
                && body.required("model").asText().equals("qwen3.7-text-rerank")
                && body.required("top_n").asInt() == docs.size() && !body.required("return_documents").asBoolean(true));
        if (query.equals(PROBE) && docs.equals(FIXED)) return "PROBE_RANK";
        check(phase.equals("SEARCH") && QUERIES.contains(query) && DOCS.containsAll(docs));
        return "RANK";
    }

    // 同步预扣实际 HTTP 发送。相同输入逐项比对模型数值，失败不退还次数或自动补发。
    static synchronized ClientHttpResponse send(org.springframework.http.HttpRequest request, byte[] bytes,
                org.springframework.http.client.ClientHttpRequestExecution next) throws IOException {
        try {
            window();
            check(!phase.equals("CLOSED") && used < 1300);
            JsonNode body = JSON.readTree(bytes);
            String type = permit(request.getURI().toString(), body);
            String id = sha(bytes);
            int number = ++used;
            log("SEND " + number + " " + type + " " + id + " " + bytes.length + " " + body.path("documents").size());
            long start = System.nanoTime();
            try (var response = next.execute(request, bytes)) {
                var status = response.getStatusCode();
                var headers = response.getHeaders();
                var raw = response.getBody().readNBytes(16777217);
                String ref = headers.getFirst("X-Request-ID");
                log("REPLY " + number + " " + status.value() + " " + raw.length + " " + (System.nanoTime() - start)
                        + " " + (ref == null ? "MISSING" : sha(ref.getBytes(UTF_8))));
                check(ref != null && status.value() == 200 && raw.length <= 16777216);
                var result = JSON.readTree(raw);
                boolean rank = body.has("documents");
                var entries = result.required(rank ? "results" : "data");
                Map<Integer, String> values = new TreeMap<>();
                for (var item : entries) {
                    int index = item.required("index").intValue();
                    String value = rank ? Double.toHexString(item.required("relevance_score").doubleValue())
                            : sha(Base64.getDecoder().decode(item.required("embedding").asText()));
                    check(values.put(index, value) == null);
                    log("VALUE " + number + " " + index + " " + value);
                }
                check(values.size() == body.required(rank ? "documents" : "input").size());
                String prior = SEEN.putIfAbsent(id, values.toString());
                check(prior == null || prior.equals(values.toString()));
                return new ClientHttpResponse() {
                    public HttpStatusCode getStatusCode() { return status; }
                    public String getStatusText() { return "OK"; }
                    public HttpHeaders getHeaders() { return headers; }
                    public InputStream getBody() { return new ByteArrayInputStream(raw); }
                    public void close() { }
                };
            }
        } catch (RuntimeException | IOException failure) {
            stopped = true;
            log("STOP " + used + " " + failure.getClass().getSimpleName());
            throw failure;
        }
    }

    @Bean
    static BeanPostProcessor outbound() {
        return new BeanPostProcessor() {
            public Object postProcessAfterInitialization(Object bean, String name) {
                if (bean instanceof RestClient.Builder client && name.equals("ragProtectedRestClientBuilder")) {
                    client.requestInterceptor(R01Live::send);
                }
                return bean;
            }
        };
    }

    static RagAuthEnvelope sign(RagIndexEvent event) {
        long now = Instant.now().getEpochSecond();
        return RagRequestSigner.sign(new RagAuthEnvelope(1, "listing-current", "rag-service", "listing-master-service",
                RagOperation.SUBMIT, event.requestId(), RagCanonicalHash.requestHash(event), RagActorMode.SERVICE,
                "listing-master-service", now, now + 60, null, null), System.getenv("LISTING_RAG_RPC_SECRET").getBytes(UTF_8));
    }

    // 仅五个确定的单路样本在第二版写入前拦截向量端。其余读写一律走真实存储。
    record Lag(IndexSink actual) implements IndexSink {
        public Backend backend() { return Backend.VECTOR; }
        public Optional<StoredRevision> inspect(String space, String id) { return actual.inspect(space, id); }
        public void delete(IndexDocument d) { actual.delete(d); }
        public void upsert(IndexDocument d) { throw new IllegalStateException("DIGEST_REQUIRED"); }
        public String upsertWithDigest(IndexDocument d) {
            if (d.revision() == 2 && SPACE.equals(d.spaceId()) && LAG.contains(d.documentId()))
                throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
            return actual.upsertWithDigest(d);
        }
    }

    static void load() throws Exception {
        var registry = app.getBean(ManagedRagSpaceRegistry.class);
        var space = registry.require(SPACE);
        var jdbc = app.getBean(JdbcTemplate.class);
        check("bk_rag_t05_qwen".equals(jdbc.queryForObject("SELECT DATABASE()", String.class))
                && jdbc.queryForObject("SELECT COUNT(*) FROM rag_document_state", Integer.class) == 0
                && space.vectorSchema().dimension() == 2560 && space.elasticsearchIndex().equals(System.getenv("T05_TARGET"))
                && space.vectorSchema().collection().equals(System.getenv("T05_TARGET")));
        phase = "LOAD";
        var plan = registry.provision(new RagProvisionRequest(1, UUID.randomUUID().toString(), SPACE, space.schemaVersion(), 2560));
        for (var f : plan.failedStages()) log("CAPABILITY " + f.stage() + " " + f.code());
        check(plan.ready());
        var rpc = app.getBean(RagIndexRpcServiceImpl.class);
        var repo = app.getBean(JdbcRagIndexRepository.class);
        try (var worker = new RagIndexWorker(repo, List.of(app.getBean(ElasticsearchProjectionStore.class),
                new Lag(app.getBean(SpringAiMilvusDocumentStore.class))))) {
            for (var event : EVENTS) {
                window();
                log("EVENT " + event.documentId() + " " + event.revision());
                rpc.submit(event, sign(event));
                boolean stale = event.revision() == 2 && STALE.contains(event.documentId());
                boolean lag = event.revision() == 2 && LAG.contains(event.documentId());
                if (!stale) worker.apply(SPACE, event.documentId());
                var row = jdbc.queryForMap("SELECT state,keyword_applied_revision,vector_applied_revision,keyword_error,"
                        + "vector_error,listing_vector_sha256 FROM rag_document_state WHERE space_id=? AND document_id=?",
                        SPACE, event.documentId());
                log("INDEX " + event.documentId() + " " + row.get("state") + " " + row.get("keyword_applied_revision")
                        + " " + row.get("vector_applied_revision") + " " + row.get("keyword_error") + " "
                        + row.get("vector_error") + " " + row.get("listing_vector_sha256"));
                check((stale ? "ACCEPTED" : lag ? "RETRY_PENDING" : "APPLIED").equals(row.get("state")));
                if (lag) check("DEPENDENCY_UNAVAILABLE".equals(row.get("vector_error")));
            }
        }
    }

    static void perform(String action) throws Exception {
        window();
        switch (action) {
            case "PROBE" -> {
                check("CLOSED".equals(phase) && used == 0);
                phase = action;
                var pair = app.getBean(ListingModelSwitch.class);
                var profile = app.getBean(ManagedRagSpaceRegistry.class).require(SPACE).rerankProfile();
                for (int i = 0; i < 2; i++) {
                    try (var ignored = RagHttpDeadline.open(Duration.ofSeconds(5))) {
                        pair.proof().inspectEmbedding(pair.models());
                    }
                    try (var ignored = RagHttpDeadline.open(Duration.ofSeconds(8))) {
                        pair.proof().inspectRerank(pair.models()::rerank, profile);
                    }
                }
                check(used == 4);
                phase = "CHECKED";
            }
            case "LOAD" -> {
                check("CHECKED".equals(phase) && used == 4);
                load();
                phase = "LOADED";
            }
            case "SEARCH" -> {
                check("LOADED".equals(phase));
                phase = "SEARCH";
            }
            case "CLOSE" -> phase = "CLOSED";
            default -> throw new IllegalArgumentException();
        }
        log("DONE " + action + " " + used);
    }

    public static void main(String[] args) throws Exception {
        fixtures();
        app = new SpringApplicationBuilder(RagApplication.class, R01Live.class).run(args);
        try (var server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
            server.bind(UnixDomainSocketAddress.of("read.sock"));
            try (var lines = Files.lines(LOG.resolve("calls.log"))) {
                used = Math.toIntExact(lines.filter(line -> line.contains(" SEND ")).count());
            }
            while (server.isOpen()) {
                try (var socket = server.accept()) {
                    String action = new String(Channels.newInputStream(socket).readNBytes(32), UTF_8);
                    try {
                        perform(action);
                        Channels.newOutputStream(socket).write(("OK " + used).getBytes(UTF_8));
                    } catch (Exception e) {
                        stopped = true;
                        log("BLOCKED " + phase + " " + e.getClass().getSimpleName() +
                                (e instanceof RagException r ? " " + r.code() + " " + r.field() : ""));
                        Channels.newOutputStream(socket).write("BLOCKED".getBytes(UTF_8));
                    }
                } catch (IOException e) { stopped = true; }
            }
        }
    }
}
