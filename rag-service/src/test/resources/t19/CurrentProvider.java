package com.bkanent.rag.evaluation;

import com.bkanent.common.rag.*;
import com.bkanent.common.rpc.*;
import com.bkanent.rag.config.ManagedRagSpaceRegistry;
import com.bkanent.rag.config.RagCapabilityProbe;
import com.bkanent.rag.config.RagProperties;
import com.bkanent.rag.config.RagSecurityProperties;
import com.bkanent.rag.index.JdbcRagIndexRepository;
import com.bkanent.rag.index.RagIndexService;
import com.bkanent.rag.rerank.RerankValidator;
import com.bkanent.rag.retrieval.RagRetrievalService;
import com.bkanent.rag.retrieval.RecallHit;
import com.bkanent.rag.rpc.*;
import com.bkanent.rag.security.RagAccessControl;
import com.bkanent.rag.storage.ProjectionFilters;
import org.h2.jdbcx.JdbcDataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import t19.Wire;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import java.util.stream.IntStream;

import static com.bkanent.rag.config.RagSecurityProperties.bytes;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 两种授权下分别验证默认路径和本地增强路径。跨版本调用只传递方法签名与二进制消息。 */
public final class CurrentProvider {
    private static final String LISTING = "listing-master-service";
    private static final String MEMORY = "memory-service";
    private static final String PREFERENCE = "memory.preference";
    private static final String PRIVATE = MemoryRagSpaceIds.spaceId(
            MemoryRagRecordType.PREFERENCE_HISTORY, "marketing", "marketing-agent");
    private final Map<String, String> config = new HashMap<>();
    private final RagReplayFixture fixture;
    private final boolean versioned;
    private final ListingTrace trace;
    private final Map<String, List<Map<RagRecallMode, RecallHit>>> data = new HashMap<>();
    private final AtomicInteger privateRanks = new AtomicInteger();
    private String historyBlock;
    private final List<String> listingCalls = new ArrayList<>();

    public static void main(String[] args) throws Exception {
        var urls = new ArrayList<URL>();
        for (var entry : Files.readAllLines(Path.of(args[0]))) urls.add(Path.of(entry).toUri().toURL());
        Path root = Path.of(args[1]);
        RagDataset.main(new String[]{root.toString(), "dev"});
        // 不向父加载器借用当前 common。新旧两套 Dubbo 编解码器分别解析自己的 record。
        try (var legacy = new URLClassLoader(urls.toArray(URL[]::new), ClassLoader.getPlatformClassLoader())) {
            assertNotSame(RagSearchRequest.class, legacy.loadClass(RagSearchRequest.class.getName()));
            assertThrows(ClassNotFoundException.class, () -> legacy.loadClass(RagRetrievalService.class.getName()));
            for (boolean enhanced : args[2].equals("t20") ? List.of(false, true) : List.of(false)) {
                for (boolean versioned : List.of(false, true)) {
                    try (var fixture = new RagReplayFixture(root)) {
                        new CurrentProvider(fixture, versioned, enhanced, root).run(legacy);
                    }
                }
            }
        }
    }

    private CurrentProvider(RagReplayFixture fixture, boolean versioned, boolean enhanced, Path root) throws Exception {
        this.fixture = fixture;
        this.versioned = versioned;
        for (String name : List.of("token", "admin", "auth", "callback", "agent-service", "rag-service", LISTING, MEMORY)) {
            config.put(name, UUID.randomUUID().toString());
        }
        config.put("versioned", Boolean.toString(versioned));
        config.put("enhanced", Boolean.toString(enhanced));
        var homes = RagDataset.JSON.readValue(root.resolve("dev/listings.json").toFile(), RagDataset.Listing[].class);
        String neighborhood = Arrays.stream(homes).filter(h -> "VISIBLE".equals(h.state())).findFirst().orElseThrow()
                .history().get(0).document().attributes().get("title").scalar().split("·")[0];
        config.put("query", neighborhood + "的交通、学区和装修");
        if (enhanced) {
            var queries = RagDataset.JSON.readValue(root.resolve("dev/queries.json").toFile(), RagDataset.Query[].class);
            var sample = Arrays.stream(queries).map(RagDataset.Query::request)
                    .filter(q -> q.requestId().equals("dev-same-11")).findFirst().orElseThrow();
            config.put("query", sample.query());
            trace = new ListingTrace(fixture, homes, sample.query(), config);
        } else trace = null;
        String other = RagDocumentIds.preference("43", "traffic");
        add(PREFERENCE, other, new RagDocument("user_preference", other, "其他用户", Map.of(
                "userId", RagValue.string("43"), "preferenceKey", RagValue.string("traffic"), "active", RagValue.bool(true))));
        // 同用户的失效投影与另一用户的干扰项。唯一有效的历史由旧 Memory 发布。
        for (String id : List.of("b", "c")) {
            String hash = id.repeat(64);
            add(PRIVATE, "mph-" + hash + "-000", new RagDocument("memory_preference_history", id, "合成片段" + id,
                    Map.of("ownerId", RagValue.string(id.equals("c") ? "43" : "42"), "domainId", RagValue.string("marketing"),
                            "agentId", RagValue.string("marketing-agent"), "active", RagValue.bool(true),
                            "sourceVersion", RagValue.number(1), "sourceHash", RagValue.string(hash),
                            "blockId", RagValue.string(id), "dimensionId", RagValue.string("traffic"),
                            "fragmentIndex", RagValue.number(0), "fragmentCount", RagValue.number(1))));
        }
    }

    private void add(String space, String id, RagDocument doc) {
        data.computeIfAbsent(space, ignored -> new ArrayList<>()).add(fixture.addMemory(space, id, doc));
    }

    private AuthRagPrincipal authenticate(RagCredentialContext token, RagAuthEnvelope envelope) {
        boolean admin = config.get("admin").equals(token.accessToken());
        if (!admin && !config.get("token").equals(token.accessToken())) throw new RagException(RagErrorCode.FORBIDDEN);
        String caller = envelope.callerService();
        String keyId = switch (caller) {
            case LISTING -> "listing-current";
            case MEMORY -> "memory-current";
            case "rag-service" -> "rag-request";
            default -> throw new AssertionError(caller);
        };
        var callerKey = new RagSigningKey(keyId, caller, null, Set.of(RagOperation.RESOLVE_PRINCIPAL),
                bytes(config.get(caller)));
        RagRequestSigner.verify(envelope, RagCanonicalHash.credentialDigest(token), "auth-service",
                RagOperation.RESOLVE_PRINCIPAL, envelope.requestId(), token, callerKey, Instant.now());
        // 最后一个撤权用例只改变合成账号状态，沿原协议重新签发身份结果。
        boolean active = trace == null || trace.accountActive(caller);
        long now = Instant.now().getEpochSecond();
        String role = admin ? "ADMIN" : "BROKER";
        var principal = versioned
                ? new AuthRagPrincipal(42L, role, active, true, now + 300, AuthRagPrincipal.VERSIONED_AUTHORIZATION_VERSION,
                        7, 3, admin, List.of(role), admin ? List.of("rag.space.manage") : List.of("listing.read", "memory.search"), null)
                : new AuthRagPrincipal(42L, role, active, true, now + 300);
        var proof = new RagAuthEnvelope(1, "auth-response", caller, "auth-service",
                RagOperation.RESOLVE_PRINCIPAL_RESPONSE, envelope.requestId(), RagCanonicalHash.principalHash(principal),
                RagActorMode.USER, "42", now, now + 60, RagCanonicalHash.credentialDigest(token), null);
        return principal.withAttestation(RagRequestSigner.sign(proof, bytes(config.get("auth"))));
    }

    private RagRetrievalService.Recall route(RagRecallMode mode) {
        return (space, text, filters, limit, time) -> {
            if (space.spaceId().equals(RagDataset.SPACE)) {
                assertEquals(config.get("query"), text);
                assertTrue(filters.contains(new RagFilter("active", RagFilterOperator.EQ, RagValue.bool(true))));
                return fixture.recall(mode, text, filters, limit);
            }
            return data.get(space.spaceId()).stream().map(entry -> entry.get(mode))
                    .filter(hit -> ProjectionFilters.matches(hit.candidate().metadata(), filters)).limit(limit).toList();
        };
    }

    @SuppressWarnings("unchecked")
    private void run(ClassLoader legacy) throws Exception {
        var keys = Map.of("listing-current", new RagSecurityProperties.TrustedKey(LISTING, LISTING,
                        Set.of(RagOperation.SEARCH, RagOperation.INSPECT, RagOperation.PROVISION,
                                RagOperation.SUBMIT, RagOperation.REPLAY), config.get(LISTING)),
                "memory-current", new RagSecurityProperties.TrustedKey(MEMORY, MEMORY,
                        Set.of(RagOperation.SEARCH, RagOperation.MEMORY_SEARCH, RagOperation.SUBMIT, RagOperation.GET_STATUS),
                        config.get(MEMORY)));
        var properties = new RagSecurityProperties(keys, "rag-request", config.get("rag-service"),
                "auth-response", config.get("auth"), versioned);
        var access = new RagAccessControl(fixture, properties, () -> this::authenticate, Clock.systemUTC());
        var old = Thread.currentThread().getContextClassLoader();
        Class<?> type = legacy.loadClass("com.bkanent.memory.service.LegacyConsumers");
        Object client;
        BiFunction<String, byte[][], byte[][]> callback;
        try {
            Thread.currentThread().setContextClassLoader(legacy);
            var legacyConfig = new HashMap<>(config);
            legacyConfig.remove("rag-service");
            client = type.getConstructor(Map.class).newInstance(Map.copyOf(legacyConfig));
            callback = (BiFunction<String, byte[][], byte[][]>) type.getMethod("callback").invoke(client);
        } finally {
            Thread.currentThread().setContextClassLoader(old);
        }
        var permit = RagBusinessContract.memoryAuthorizer(Wire.client(RagCandidateAuthorizationRpcService.class, callback),
                config.get("callback"));
        var space = fixture.require(RagDataset.SPACE);
        var probes = List.of(RagStage.KEYWORD, RagStage.VECTOR, RagStage.EMBEDDING, RagStage.RERANK)
                .stream().map(stage -> {
                    var probe = mock(RagCapabilityProbe.class);
                    when(probe.stage()).thenReturn(stage);
                    return probe;
                }).toList();
        var registry = new ManagedRagSpaceRegistry(new RagProperties(Map.of(space.spaceId(), space)),
                () -> probes, Clock.systemUTC());
        RagRetrievalService.Rerank rerank = (query, candidates, profile) -> {
            if (trace == null && query.equals(config.get("query"))) listingCalls.add(query);
            if (candidates.stream().anyMatch(c -> c.sourceType().equals("memory_preference_history"))) {
                assertEquals(List.of(historyBlock), candidates.stream().map(RagCandidate::sourceId).toList());
                privateRanks.incrementAndGet();
            }
            assertTrue(candidates.stream().noneMatch(c -> c.content().equals("其他用户")));
            var scores = IntStream.range(0, candidates.size())
                    .mapToObj(i -> new RerankValidator.RankedIndex(i, .8)).toList();
            return new RerankValidator().apply(candidates, scores, profile);
        };
        var keyword = route(RagRecallMode.KEYWORD);
        var vector = route(RagRecallMode.VECTOR);
        var retrieval = trace == null
                ? new RagRetrievalService(fixture, keyword, vector, rerank, fixture.ledger::visible, permit, 4)
                : trace.enhanced(keyword, vector, rerank, permit);
        try {
            var server = new Wire();
            server.bind(RagPrincipalRpcService.class, this::authenticate);
            var rpc = new RagRetrievalRpcServiceImpl(access, retrieval);
            server.bind(RagRetrievalRpcService.class, trace == null ? rpc : trace.observe(rpc));
            server.bind(MemoryRagRetrievalRpcService.class, new MemoryRagRetrievalRpcServiceImpl(access, retrieval));
            var index = indexLedger();
            server.bind(RagIndexRpcService.class, writer(access, index));
            server.bind(RagSpaceAdminRpcService.class, new RagSpaceAdminRpcServiceImpl(access, registry, index));
            try {
                Thread.currentThread().setContextClassLoader(legacy);
                type.getMethod("exercise", BiFunction.class).invoke(client, server);
            } finally {
                Thread.currentThread().setContextClassLoader(old);
            }
            for (var probe : probes) {
                verify(probe, times(2)).inspect(space);
                boolean storage = probe.stage() == RagStage.KEYWORD || probe.stage() == RagStage.VECTOR;
                verify(probe, times(storage ? 1 : 0)).provision(space);
            }
            assertEquals(1, privateRanks.get());
            if (trace == null) {
                assertEquals(2, listingCalls.size());
                System.out.printf("T19 versioned=%s strategy=rrf-v1 listingCalls=%d privateRanks=%d admin=inspect,provision,replay PASS%n",
                        versioned, listingCalls.size(), privateRanks.get());
            } else {
                trace.verify(versioned);
            }
        } finally {
            registry.close();
            retrieval.close();
        }
    }

    private RagIndexService indexLedger() throws Exception {
        // 写入只落本次 H2，复用仓库既有控制表建表语句，不启动外部索引任务。
        var db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:t19_" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        var jdbc = new JdbcTemplate(db);
        String ddl = Files.readString(Path.of("../sql/migrations/20261012_rag_control.sql"))
                .replaceAll("(?m)^--.*$", "").replaceAll("CREATE DATABASE[^;]*;", "")
                .replace("USE bk_rag;", "").replace(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin", "");
        for (var sql : ddl.split(";")) if (!sql.isBlank()) jdbc.execute(sql);
        return new RagIndexService(new JdbcRagIndexRepository(db));
    }

    private RagIndexRpcService writer(RagAccessControl access, RagIndexService index) {
        var provider = new RagIndexRpcServiceImpl(access, index);
        return new RagIndexRpcService() {
            private String firstEvent;
            @Override public RagIndexStatus submit(RagIndexEvent event, RagAuthEnvelope envelope) {
                var status = provider.submit(event, envelope);
                if (PRIVATE.equals(event.spaceId())) {
                    assertNull(historyBlock);
                    historyBlock = event.document().sourceId();
                    add(event.spaceId(), event.documentId(), event.document());
                } else if (PREFERENCE.equals(event.spaceId()) && firstEvent == null) {
                    firstEvent = status.eventId();
                    // 仅模拟双路应用成功的快照，不能把 ACCEPTED 当成已完成索引。
                    add(event.spaceId(), event.documentId(), event.document());
                } else if (PREFERENCE.equals(event.spaceId())) assertEquals(firstEvent, status.eventId());
                return status;
            }
            @Override public RagIndexStatus getStatus(RagStatusRequest request, RagAuthEnvelope envelope) {
                return provider.getStatus(request, envelope);
            }
        };
    }
}
