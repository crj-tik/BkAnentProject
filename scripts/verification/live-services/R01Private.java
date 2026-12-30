package com.bkanent.memory.service;

import com.bkanent.common.memory.*;
import com.bkanent.common.rag.*;
import com.bkanent.common.rpc.RagCandidateAuthorizationRpcService;
import com.bkanent.memory.config.MemoryRagProperties;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.apache.dubbo.config.ApplicationConfig;
import org.apache.dubbo.config.ReferenceConfig;
import org.apache.dubbo.config.RegistryConfig;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.io.OutputStream;
import java.io.PrintStream;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;

import static java.nio.charset.StandardCharsets.UTF_8;

/** 工作台独立调用端。只构造本轮合成私有偏好，不能指定外部文档、地址或任意请求。 */
public final class R01Private {
    private static final ObjectMapper JSON = JsonMapper.builder().addModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS).build();
    private static final String ZERO = "0".repeat(64);
    private static String phase = "INIT";
    private final JsonNode input;
    private final MemoryContextKey context;
    private final Instant time;
    private final String run;
    private final boolean regional;
    private RagIndexEvent projection;

    private R01Private(JsonNode input) {
        this.input = input;
        run = UUID.fromString(input.required("run").asText()).toString();
        time = Instant.parse(input.required("time").asText()).truncatedTo(ChronoUnit.MICROS);
        regional = "region".equals(input.required("action").asText());
        String owner = regional ? UUID.fromString(input.required("base").asText()).toString() : run;
        String domain = regional || "marketing".equals(input.required("action").asText()) ? "marketing" : "listing";
        context = new MemoryContextKey("t05-" + owner, domain, domain + "-agent", "c-" + run);
    }

    private MemoryMessage message(String hash) {
        var ref = new MemorySourceRef(MemorySourceRef.Kind.MESSAGE, context, "m-" + run, "e-" + run, 1L,
                new MemoryRevision(1, hash, "message.v2"));
        return new MemoryMessage(ref.sourceId(), context, 1, new MemoryAssociation("matter-1", "run-1", "task-1", null),
                MemoryMessage.Role.USER, regional ? "合成偏好：城北" : "合成偏好：预算100万", List.of(), List.of(), ref);
    }

    private Map<String, Object> fixture() {
        phase = "MESSAGE";
        var message = message(MemoryCanonicalHash.messageHash(message(ZERO)));
        var dep = new MemorySourceDependency(message.source(), null);
        var key = new PreferenceBlockKey(context.ownerId(), context.ownerId(), MemoryScope.privateScope(
                context.domainId(), context.agentId()), regional ? "region" : "budget");
        String id = "p-" + key.identityHash();
        phase = "PREFERENCE";
        var candidate = new MemoryPreferenceAssessment(regional ? "region" : "budget", PreferenceTransition.Assessment.PREFERENCE,
                PreferenceTransition.Change.OBSERVATION, PreferenceTransition.Polarity.AFFIRMATIVE, MemoryJsonValue.string(regional ? "城北" : "100万"),
                null, null, null, null, List.of(), .9, "t05-v1", dep);
        String tid = "t-" + MemoryCanonicalHash.contentHash(List.of(id, context, message.source().sourceEventId()));
        var transition = new PreferenceTransition(tid, 1, 1, candidate.assessment(), candidate.change(),
                candidate.polarity(), candidate.value(), null, null, time, time, time, null,
                List.of(), candidate.confidence(), candidate.extractionVersion(), List.of(dep));
        var state = new PreferenceStateReducer().reduce(List.of(transition), time, null);
        var draft = new PreferenceBlock(id, key, new MemoryRevision(1, ZERO, "preference.v2.1"), MemoryState.ACTIVE,
                state, new PreferenceHistoryCursor(id, 1, 1, 0));
        var block = new PreferenceBlock(id, key, new MemoryRevision(1, PreferenceHistoryService.blockHash(draft),
                draft.version().schemaVersion()), MemoryState.ACTIVE, state, draft.historyStart());
        phase = "PROJECT";
        var jdbc = new JdbcTemplate(new DriverManagerDataSource(
                "jdbc:mysql://mysql:3306/bk_memory?sslMode=REQUIRED&serverTimezone=Asia/Shanghai",
                "r01_t05_memory", input.required("password").asText()));
        var properties = new MemoryRagProperties();
        properties.setDomainProjectionEnabled(true);
        // 复用真实投影生成器，仅接收唯一片段，禁止调用发布器写入发件箱。
        var capture = new MemoryRagProjectionService(jdbc, JSON) {
            @Override public RagIndexEvent publish(String space, String docId, String schema, RagDocument doc) {
                if (projection != null || doc == null || !id.equals(doc.sourceId())) throw new IllegalStateException();
                return projection = new RagIndexEvent(1, run, run, space, docId, 1, schema, RagIndexOperation.UPSERT,
                        RagCanonicalHash.documentHash(RagIndexOperation.UPSERT, doc), doc, time);
            }
        };
        new MemoryV2RagProjectionService(capture, properties, jdbc).preference(block, List.of(transition));
        return Map.of("run", run, "contextId", MemoryArchiveStore.key(context), "message", message, "source", dep,
                "block", block, "transition", transition, "candidateHash", MemoryCanonicalHash.contentHash(candidate),
                "transitionHash", MemoryCanonicalHash.contentHash(transition), "projection", projection);
    }

    private String check(RagCandidateAuthorizationRpcService service, String kind) {
        phase = kind;
        var search = new RagSearchRequest(1, UUID.randomUUID().toString(), projection.spaceId(), "t05-private",
                List.of(), new RagRecallOptions(false, RagRecallMode.KEYWORD, 5, null), null, false, null, 5,
                RagFailurePolicy.STRICT).normalized();
        var props = new MemoryRagProperties();
        byte[] key = input.required("MEMORY_RAG_RPC_SECRET").asText().getBytes(UTF_8);
        props.setSigningSecret(new String(key, UTF_8));
        var owner = kind.equals("OTHER_OWNER") ? new MemoryContextKey("other-" + run, context.domainId(),
                context.agentId(), context.conversationId()) : context;
        var type = MemoryRagRecordType.PREFERENCE_HISTORY;
        var scope = new MemoryRagSecurity(props, null).memoryScope(search, owner, type, null, List.of(), null);
        long now = Instant.now().getEpochSecond();
        if (kind.equals("EXPIRED_SCOPE")) {
            scope = MemoryRagScopeSigner.sign(new MemoryRagAuthorizationScope(scope.contractVersion(), scope.keyId(),
                    scope.issuerService(), owner.ownerId(), owner.domainId(), owner.agentId(), owner.conversationId(),
                    null, type, scope.spaceId(), scope.requestId(), scope.requestHash(), List.of(), null,
                    now - 40, now - 10, null), key);
        }
        var ref = new RagCandidateReference(projection.documentId(), projection.document().sourceType(),
                projection.document().sourceId(), kind.equals("BAD_VERSION") ? 2 : 1, projection.schemaVersion(),
                kind.equals("BAD_HASH") ? ZERO : projection.contentHash());
        var request = new RagCandidateAuthorizationRequest(1, search, List.of(ref));
        long issued = kind.equals("EXPIRED_CALLER") ? now - 40 : now;
        var auth = RagRequestSigner.sign(new RagAuthEnvelope(1, input.required("RAG_MEMORY_CANDIDATE_KEY_ID").asText(),
                "memory-service", "rag-service", RagOperation.AUTHORIZE_CANDIDATES, search.requestId(),
                RagCanonicalHash.requestHash(request), RagActorMode.SERVICE, "rag-service", issued, issued + 10, null, null),
                input.required("RAG_MEMORY_CANDIDATE_KEY_SECRET").asText().getBytes(UTF_8));
        RagCandidateAuthorizationResponse response;
        try {
            response = service.authorize(request, auth, scope);
        } catch (RagException e) {
            if (kind.equals("EXPIRED_CALLER") && e.code() == RagErrorCode.AUTHENTICATION_EXPIRED
                    || kind.equals("EXPIRED_SCOPE") && e.code() == RagErrorCode.AUTHENTICATION_FAILED) return search.requestId();
            throw e;
        }
        // 过期必须精确拒绝，依赖超时、空响应、无关异常或多返回一条均不算通过。
        if (kind.startsWith("EXPIRED") || response.contractVersion() != 1 || !search.requestId().equals(response.requestId())
                || !response.authorizedDocumentIds().equals(kind.equals("CURRENT") ? List.of(ref.documentId()) : List.of())) {
            throw new IllegalStateException();
        }
        return search.requestId();
    }

    private Map<String, String> probe(boolean present) {
        phase = "RPC";
        var app = new ApplicationConfig("rag-service");
        app.setQosEnable(false);
        var reference = new ReferenceConfig<RagCandidateAuthorizationRpcService>();
        reference.setApplication(app);
        reference.setInterface(RagCandidateAuthorizationRpcService.class);
        reference.setRegistry(new RegistryConfig("N/A"));
        reference.setUrl("dubbo://127.0.0.1:20891?serialization=fastjson2ctor&prefer.serialization=fastjson2ctor");
        reference.setInjvm(false);
        reference.setRetries(0);
        reference.setTimeout(5000);
        try {
            var service = reference.get();
            var results = new LinkedHashMap<String, String>();
            for (String kind : present ? List.of("CURRENT", "OTHER_OWNER", "BAD_VERSION", "BAD_HASH",
                    "EXPIRED_SCOPE", "EXPIRED_CALLER") : List.of("ABSENT")) results.put(kind, check(service, kind));
            return results;
        } finally {
            reference.destroy();
        }
    }

    public static void main(String[] args) {
        var out = System.out;
        System.setOut(new PrintStream(OutputStream.nullOutputStream()));
        System.setErr(System.out);
        try {
            var job = new R01Private(JSON.readTree(System.in));
            var data = job.fixture();
            Object result = switch (job.input.required("action").asText()) {
                case "fixture", "marketing", "region" -> data;
                case "absent" -> job.probe(false);
                case "present" -> job.probe(true);
                default -> throw new IllegalArgumentException();
            };
            out.print(JSON.writeValueAsString(result));
        } catch (Throwable error) {
            String reason = error instanceof RagException e ? e.code().name() : error.getClass().getSimpleName();
            out.print("ERROR_" + phase + "_" + reason);
        }
        out.flush();
        System.exit(0);
    }
}
