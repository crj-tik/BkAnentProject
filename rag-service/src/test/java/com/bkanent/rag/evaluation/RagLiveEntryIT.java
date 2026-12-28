package com.bkanent.rag.evaluation;

import com.bkanent.common.rag.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.io.UrlResource;
import org.springframework.core.type.classreading.SimpleMetadataReaderFactory;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;

import java.lang.reflect.Proxy;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.jar.JarFile;

import static com.bkanent.rag.evaluation.RagDataset.*;
import static org.junit.jupiter.api.Assertions.*;

/** 只加载五个冻结制品，不启动服务。原版入口不能承载的条件在派发前整组拦截。 */
class RagLiveEntryIT {
    private static final List<String> APPS = List.of("agent-service", "auth-service", "listing-master-service",
            "memory-service", "rag-service");

    @Test
    void checkFrozenEntry(@TempDir Path temporary) throws Exception {
        var original = Path.of(System.getProperty("rag.live.original")).toRealPath();
        var inventory = JSON.readTree(Path.of(System.getProperty("rag.live.inventory")).toFile());
        assertEquals(RagLiveBusiness.BASE, inventory.required("sourceSha").asText());
        assertEquals("T05-LIVE", inventory.required("gate").asText());
        assertEquals(RagLiveBusiness.BASE, git(original, "rev-parse", "HEAD"));
        assertEquals("", git(original, "status", "--porcelain"));
        checkJars(temporary, original, inventory, false);
    }

    static void checkJars(Path temporary, Path original, com.fasterxml.jackson.databind.JsonNode inventory,
                          boolean candidate) throws Exception {
        var urls = new ArrayList<URL>();
        for (String app : APPS) {
            var jar = original.resolve(app + "/target/" + app + "-1.0.0-SNAPSHOT.jar");
            var hash = java.security.MessageDigest.getInstance("SHA-256");
            try (var in = new java.security.DigestInputStream(Files.newInputStream(jar), hash)) {
                in.transferTo(java.io.OutputStream.nullOutputStream());
            }
            assertEquals(inventory.required("jars").required(app).asText(), HexFormat.of().formatHex(hash.digest()));
            try (var archive = new JarFile(jar.toFile())) {
                var entry = archive.getManifest().getMainAttributes().getValue("Start-Class");
                assertNotNull(archive.getEntry("BOOT-INF/classes/" + entry.replace('.', '/') + ".class"));
                // 契约只从已验摘要的实际制品读取，多服务内嵌的同名公共包必须相同。
                for (var module : List.of("common", "common-memory")) {
                    var lib = archive.getJarEntry("BOOT-INF/lib/" + module + "-1.0.0-SNAPSHOT.jar");
                    if (lib == null && module.equals("common-memory")) continue;
                    assertNotNull(lib);
                    var copy = temporary.resolve(module + ".jar");
                    try (var in = archive.getInputStream(lib)) {
                        if (Files.exists(copy)) assertEquals(digest(copy), digest(in.readAllBytes()));
                        else Files.copy(in, copy);
                    }
                }
            }
            urls.add(new URL("jar:" + jar.toUri() + "!/BOOT-INF/classes/"));
        }
        for (var module : List.of("common", "common-memory")) {
            urls.add(temporary.resolve(module + ".jar").toUri().toURL());
        }
        var root = temporary.resolve("data");
        RagDataset.main(new String[]{root.toString(), "dev"});
        new RagDatasetAudit().audit(root, "dev");
        try (var frozen = new URLClassLoader(urls.toArray(URL[]::new), RagLiveEntryIT.class.getClassLoader()) {
            @Override protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                // 原版公共契约及业务类型均禁止回落到当前分支。
                if (!name.startsWith("com.bkanent.")) return super.loadClass(name, resolve);
                var loaded = findLoadedClass(name);
                if (loaded == null) loaded = findClass(name);
                if (resolve) resolveClass(loaded);
                return loaded;
            }
        }) {
            checkMapping(frozen, "agent.controller.AgentController", "listingRag", RagLiveBusiness.AGENT);
            checkMapping(frozen, "memory.controller.MemoryController", "searchMemory", RagLiveBusiness.MEMORY);
            for (String rpc : List.of("auth.rpc.RagPrincipalRpcServiceImpl", "rag.rpc.RagRetrievalRpcServiceImpl",
                    "memory.rpc.MemoryV2RpcServiceImpl", "rag.rpc.MemoryRagRetrievalRpcServiceImpl",
                    "rag.rpc.RagIndexRpcServiceImpl", "rag.rpc.RagSpaceAdminRpcServiceImpl",
                    "listing.rpc.RagListingDomainRpcServiceImpl", "memory.rpc.RagCandidateAuthorizationRpcServiceImpl")) {
                assertSame(frozen, frozen.loadClass("com.bkanent." + rpc).getClassLoader());
            }
            var agent = frozen.loadClass("com.bkanent.agent.model.rag.ListingRagQueryRequest");
            var listing = frozen.loadClass("com.bkanent.common.rag.RagListingSearchRequest");
            for (var type : List.of(agent, listing)) {
                assertFalse(Arrays.stream(type.getRecordComponents()).anyMatch(c -> c.getName().equals("listingId")));
            }
            var bridge = new FrozenBridge(frozen);
            var service = bridge.service(frozen);
            var search = service.getClass().getMethod("query", agent);
            if (candidate) {
                checkMapping(frozen, "agent.controller.FilteredListingController", "query",
                        "/agent/rag/listings/query-filtered");
                for (String type : List.of("agent.controller.FilteredListingController",
                        "listing.rpc.RagFilteredListingRpcServiceImpl", "listing.rag.ListingProjectionSource",
                        "memory.service.PrivatePreferencePolicy")) {
                    var bean = frozen.loadClass("com.bkanent." + type);
                    assertSame(frozen, bean.getClassLoader());
                    var active = org.springframework.core.env.Profiles.of(
                            bean.getAnnotation(org.springframework.context.annotation.Profile.class).value());
                    assertFalse(active.matches(Set.of("distributed")::contains));
                    assertFalse(active.matches(Set.of("local", "t05-live-candidate")::contains));
                    assertTrue(active.matches(Set.of("distributed", "t05-live-candidate")::contains));
                }
            }
            var queries = JSON.readValue(root.resolve("dev/queries.json").toFile(), Query[].class);
            var unsupported = new ArrayList<String>();
            int reordered = 0;
            for (var query : queries) {
                var request = query.request();
                var body = RagLiveBusiness.agentBody(request);
                if (body.isEmpty()) {
                    assertTrue(request.filters().stream().anyMatch(f -> f.field().equals("listingId")));
                    unsupported.add(request.requestId());
                    // 先保留旧契约的拒绝结果。独立入口只有请求对象，绝不传入答案或事实。
                    if (candidate) bridge.filtered(frozen, service, request);
                    continue;
                }
                // 模拟认证完成后的主体绑定。原 Agent 负责分配本次 RPC 标识、签名并调用领域接口。
                search.invoke(service, JSON.treeToValue(body.get().put("userId", "7"), agent));
                ObjectNode rpc = bridge.received.getAndSet(null);
                assertNotNull(rpc);
                assertTrue(bridge.ids.add(rpc.required("requestId").asText()));
                rpc.put("requestId", request.requestId());
                var actual = JSON.treeToValue(rpc, RagSearchRequest.class);
                assertEquals(request.filters().size(), actual.filters().size());
                assertEquals(Set.copyOf(request.filters()), Set.copyOf(actual.filters()));
                if (!request.filters().equals(actual.filters())) reordered++;
                ObjectNode expected = JSON.valueToTree(request);
                expected.set("filters", JSON.valueToTree(actual.filters()));
                assertEquals(expected, JSON.valueToTree(actual));
            }
            var result = JSON.createObjectNode();
            if (candidate) result.put("gate", "T05-LIVE-CANDIDATE").put("parent", RagLiveBusiness.BASE)
                    .put("sourceDigest", inventory.required("sourceDigest").textValue());
            else result.put("gate", "T05-LIVE").put("sourceSha", RagLiveBusiness.BASE);
            result.put("scope", "OFFLINE_ENTRY").put("queries", queries.length)
                    .put("representable", queries.length - unsupported.size()).put("filterOrderChanged", reordered)
                    .put("status", unsupported.isEmpty() ? "MAPPING_ONLY" : "BLOCKED")
                    .put("dispatched", 0).put("authorized", false);
            result.set("unsupportedListingId", JSON.valueToTree(unsupported));
            result.put("signedInProcess", bridge.ids.size());
            if (candidate) {
                assertEquals(20, bridge.filteredIds.size());
                assertTrue(Collections.disjoint(bridge.ids, bridge.filteredIds));
                result.put("legacyStatus", "BLOCKED").put("filteredSignedInProcess", bridge.filteredIds.size())
                        .put("candidateRepresentable", bridge.ids.size() + bridge.filteredIds.size())
                        .put("status", "REVIEW_REQUIRED");
            }
            result.put("legacyMemoryHttp", RagLiveBusiness.MEMORY)
                    .put("privateMemoryRpc", "MemoryV2RpcService.searchPreferences")
                    .put("liveMemoryCallbacks", 0);
            result.set("jars", inventory.required("jars"));
            result.put("devManifest", digest(root.resolve("dev/manifest.json")));
            assertEquals(10, reordered);
            var file = Path.of(System.getProperty(candidate ? "rag.live.candidateResult" : "rag.live.result"));
            Files.write(file, JSON.writerWithDefaultPrettyPrinter().writeValueAsBytes(result),
                    java.nio.file.StandardOpenOption.CREATE_NEW);
            System.out.printf("T05-LIVE OFFLINE_ENTRY total=%d unsupported=%d reordered=%d dispatched=0%n",
                    queries.length, unsupported.size(), reordered);
            assertEquals(120, queries.length);
            assertEquals(20, unsupported.size());
            assertEquals(100, bridge.ids.size());
        }
    }

    private static void checkMapping(URLClassLoader frozen, String controller, String method, String path) throws Exception {
        var resource = frozen.findResource("com/bkanent/" + controller.replace('.', '/') + ".class");
        assertNotNull(resource);
        var metadata = new SimpleMetadataReaderFactory(frozen).getMetadataReader(new UrlResource(resource))
                .getAnnotationMetadata();
        var prefix = metadata.getAnnotations().get(RequestMapping.class).getStringArray("value");
        var mapping = metadata.getAnnotatedMethods(PostMapping.class.getName()).stream()
                .filter(m -> method.equals(m.getMethodName())).findFirst().orElseThrow();
        var suffix = mapping.getAnnotations().get(PostMapping.class).getStringArray("value");
        assertEquals(1, prefix.length);
        assertEquals(1, suffix.length);
        assertEquals(path, prefix[0] + suffix[0]);
    }

    /** 只在进程内接收原版 Agent 签名调用。无网络、真实身份或密钥，不模拟业务命中。 */
    private static final class FrozenBridge {
        private final Set<String> ids = new HashSet<>();
        private final Set<String> filteredIds = new HashSet<>();
        private final AtomicReference<ObjectNode> received = new AtomicReference<>();
        private final String secret = UUID.randomUUID().toString();
        private final String token = UUID.randomUUID().toString();
        private final Object provider;

        FrozenBridge(ClassLoader frozen) throws Exception {
            var domain = frozen.loadClass("com.bkanent.common.rpc.RagListingDomainRpcService");
            var listing = frozen.loadClass("com.bkanent.common.rag.RagListingSearchRequest");
            var facade = frozen.loadClass("com.bkanent.listing.rag.ListingRagFacade").getMethod("request", listing);
            var key = new RagSigningKey("entry", "agent-service", null, Set.of(RagOperation.SEARCH),
                    secret.getBytes(StandardCharsets.UTF_8));
            provider = Proxy.newProxyInstance(frozen, new Class<?>[]{domain}, (proxy, method, args) -> {
                assertEquals("search", method.getName());
                var input = JSON.convertValue(args[0], RagListingSearchRequest.class);
                var envelope = JSON.convertValue(args[1], RagAuthEnvelope.class);
                RagRequestSigner.verify(envelope, RagCanonicalHash.requestHash(input), "listing-master-service",
                        RagOperation.SEARCH, input.requestId(), new RagCredentialContext(token), key, Instant.now());
                assertEquals("7", envelope.actorId());
                assertTrue(received.compareAndSet(null, JSON.valueToTree(facade.invoke(null, args[0]))));
                return JSON.convertValue(Map.of("contractVersion", 1, "requestId", input.requestId(),
                        "matches", List.of(), "context", ""), method.getReturnType());
            });
        }

        void filtered(ClassLoader frozen, Object service, RagSearchRequest input) throws Exception {
            var domain = frozen.loadClass("com.bkanent.common.rpc.RagFilteredListingRpcService");
            var request = frozen.loadClass("com.bkanent.common.rag.RagSearchRequest");
            var signer = new RagSigningKey("entry", "agent-service", null, Set.of(RagOperation.SEARCH),
                    secret.getBytes(StandardCharsets.UTF_8));
            var rpc = Proxy.newProxyInstance(frozen, new Class<?>[]{domain}, (proxy, method, args) -> {
                assertEquals("search", method.getName());
                var actual = JSON.convertValue(args[0], RagSearchRequest.class);
                var auth = JSON.convertValue(args[1], RagAuthEnvelope.class);
                RagRequestSigner.verify(auth, RagCanonicalHash.requestHash(actual), "listing-master-service",
                        RagOperation.SEARCH, actual.requestId(), new RagCredentialContext(token), signer, Instant.now());
                assertEquals("7", auth.actorId());
                assertEquals(RagActorMode.USER, auth.actorMode());
                assertNotEquals(input.requestId(), actual.requestId());
                assertTrue(filteredIds.add(actual.requestId()));
                ObjectNode received = JSON.valueToTree(actual);
                received.put("requestId", input.requestId());
                assertEquals(JSON.valueToTree(input), received);
                return JSON.convertValue(Map.of("contractVersion", 1, "requestId", actual.requestId(),
                        "matches", List.of(), "context", ""), method.getReturnType());
            });
            service.getClass().getMethod("queryFiltered", request, String.class, domain)
                    .invoke(service, JSON.convertValue(input, request), "7", rpc);
        }

        Object service(ClassLoader frozen) throws Exception {
            var config = frozen.loadClass("com.bkanent.agent.config.AgentRagConsumerProperties");
            var properties = config.getConstructor().newInstance();
            config.getMethod("setKeyId", String.class).invoke(properties, "entry");
            config.getMethod("setSigningSecret", String.class).invoke(properties, secret);
            var authentication = frozen.loadClass("com.bkanent.agent.security.AgentRagRequestAuthentication");
            var signing = authentication.getConstructor(config).newInstance(properties);
            var lease = frozen.loadClass("com.bkanent.agent.security.AgentRagCredentialLeaseStore");
            var context = frozen.loadClass("com.bkanent.common.rag.RagCredentialContext")
                    .getConstructor(String.class).newInstance(token);
            var credentials = org.mockito.Mockito.mock(lease, call -> {
                assertEquals("credentials", call.getMethod().getName());
                assertEquals("7", call.getArgument(0, String.class));
                return context;
            });
            var type = frozen.loadClass("com.bkanent.agent.milvus.listing.ListingMilvusService");
            return type.getConstructor(ObjectProvider.class, config, lease, authentication)
                    .newInstance(new ObjectProvider<>() {
                        @Override public Object getIfAvailable() { return provider; }
                    }, properties, credentials, signing);
        }
    }

    private static String git(Path original, String... args) throws Exception {
        var cmd = new ArrayList<>(List.of("git", "-C", original.toString()));
        cmd.addAll(List.of(args));
        var process = new ProcessBuilder(cmd).start();
        var result = new String(process.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        assertEquals(0, process.waitFor());
        return result.strip();
    }
}
