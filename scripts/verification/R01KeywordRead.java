package com.bkanent.listing.rag;

import com.bkanent.agent.config.AgentRagConsumerProperties;
import com.bkanent.agent.security.AgentRagCredentialLeaseStore;
import com.bkanent.agent.security.AgentRagRequestAuthentication;
import com.bkanent.common.rag.*;
import com.bkanent.common.rpc.AuthPermissionRpcService;
import com.bkanent.common.rpc.RagPrincipalRpcService;
import com.bkanent.common.rpc.RagRetrievalRpcService;
import com.bkanent.listing.config.ListingRagProperties;
import com.bkanent.listing.converter.ListingConverter;
import com.bkanent.listing.mapper.ListingMapper;
import com.bkanent.listing.search.ListingKnowledgeDocumentAssembler;
import com.bkanent.memory.config.MemoryRagProperties;
import com.bkanent.memory.service.MemoryRagSecurity;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.apache.dubbo.config.ApplicationConfig;
import org.apache.dubbo.config.ReferenceConfig;
import org.apache.dubbo.config.RegistryConfig;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** 只读开发探针。三个独立 JVM 经匿名管道传递签名请求，仅 Auth 和 RAG 使用真实远程 RPC。 */
public final class R01KeywordRead {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String SPACE = "listing.knowledge";
    private static final String QUERY = "两室一厅";
    private static final ApplicationConfig APP = new ApplicationConfig();
    private static String phase = "START";

    private static void check(boolean ok) {
        if (!ok) throw new IllegalStateException();
    }

    private static <T> T rpc(Class<T> type, String address) {
        var reference = new ReferenceConfig<T>();
        reference.setApplication(APP);
        reference.setRegistry(new RegistryConfig("N/A"));
        reference.setInterface(type);
        String codec = type == AuthPermissionRpcService.class ? "fastjson2" : "fastjson2ctor";
        reference.setUrl("dubbo://" + address + "?serialization=" + codec);
        reference.setCheck(false);
        reference.setInjvm(false);
        reference.setRetries(0);
        reference.setCluster("failfast");
        reference.setTimeout(8000);
        return reference.get();
    }

    private static RagSearchRequest keyword(String id) {
        return new RagSearchRequest(1, id, SPACE, QUERY, List.of(),
                new RagRecallOptions(false, RagRecallMode.KEYWORD, 100, null), null,
                false, null, 100, RagFailurePolicy.STRICT).normalized();
    }

    private static ObjectNode child(String name, ObjectNode packet) throws Exception {
        var process = new ProcessBuilder("java", "-Xmx256m", "-XX:ActiveProcessorCount=2",
                "-Duser.home=" + Path.of("").toAbsolutePath(), "-Djava.io.tmpdir=" + Path.of("").toAbsolutePath(),
                "-cp", System.getProperty("java.class.path"), R01KeywordRead.class.getName(), name)
                .redirectError(ProcessBuilder.Redirect.DISCARD).start();
        try {
            try (var stream = process.getOutputStream()) {
                JSON.writeValue(stream, packet);
            }
            var line = process.inputReader().lines().filter(v -> v.startsWith("R01_READ ")).findFirst().orElseThrow();
            check(process.waitFor(8, TimeUnit.SECONDS));
            var answer = (ObjectNode) JSON.readTree(line.substring("R01_READ ".length()));
            if (answer.has("error")) {
                phase = name.toUpperCase(Locale.ROOT) + "_" + answer.get("error").asText();
                throw new IllegalStateException();
            }
            check(process.exitValue() == 0 && answer.required("pid").asLong() == process.pid());
            return answer;
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }

    private static ObjectNode agent(ObjectNode input) throws Exception {
        phase = "AGENT_AUTH";
        var permissions = rpc(AuthPermissionRpcService.class, "auth-service:20881");
        var beans = new StaticListableBeanFactory();
        beans.addBean("permissions", permissions);
        var properties = new AgentRagConsumerProperties();
        properties.setKeyId("agent-current");
        properties.setSigningSecret(input.required("agent").textValue());
        var leases = new AgentRagCredentialLeaseStore(properties, beans.getBeanProvider(AuthPermissionRpcService.class));
        var signer = new AgentRagRequestAuthentication(properties);
        long actor = input.required("actor").longValue();
        try (var lease = leases.openAuthorization("Bearer " + input.required("token").textValue())) {
            String user = Long.toString(actor);
            var credentials = leases.credentials(user);
            check(permissions.hasPermission(actor, "agent.rag.listing.query"));
            check(permissions.hasPermission(actor, "memory.search"));
            // 私有记忆仅验签和确认当前身份，不检索正文或伪造许可回调。
            phase = "MEMORY";
            var memory = input.deepCopy().retain("agent", "memory", "response", "responseKeyId", "actor", "token");
            var read = new MemoryRagSearchRequest(new RagSearchRequest(1, UUID.randomUUID().toString(),
                    "memory.preference", "preference history", List.of(),
                    new RagRecallOptions(false, RagRecallMode.KEYWORD, 5, null),
                    null, false, null, 5, RagFailurePolicy.STRICT).normalized(), 5, null, null);
            memory.set("read", JSON.valueToTree(read));
            memory.set("proof", JSON.valueToTree(signer.user(read, read.search().requestId(), "memory-service",
                    RagOperation.SEARCH, user, credentials)));
            var verified = child("memory", memory);
            check(verified.required("verified").asBoolean());
            phase = "AGENT_SIGN";
            var listing = input.deepCopy().retain("agent", "signing", "response", "responseKeyId", "actor", "token", "reader", "sourceIp");
            var signatures = listing.putArray("filtered");
            for (var raw : input.required("requests")) {
                var q = JSON.treeToValue(raw, RagSearchRequest.class);
                var request = new RagSearchRequest(1, UUID.randomUUID().toString(), q.spaceId(), q.query(),
                        q.filters(), q.recall(), q.fusion(), q.semanticRerank(), q.rerankCandidates(),
                        q.candidateLimit(), q.failurePolicy());
                RagListingIdFilter.require(request);
                var pair = signatures.addObject();
                pair.set("request", JSON.valueToTree(request));
                pair.set("proof", JSON.valueToTree(signer.user(request, request.requestId(), ListingRagIdentity.SERVICE,
                        RagOperation.SEARCH, user, credentials)));
            }
            // 与题面严格隔离的固定关键词请求。禁止把 20 个混合请求降格、改签后派发。
            var request = keyword(UUID.randomUUID().toString());
            listing.set("request", JSON.valueToTree(request));
            listing.set("proof", JSON.valueToTree(signer.user(request, request.requestId(), ListingRagIdentity.SERVICE,
                    RagOperation.SEARCH, user, credentials)));
            phase = "LISTING";
            var result = child("listing", listing);
            return result.put("listingPid", result.required("pid").asLong()).put("memoryPid", verified.required("pid").asLong())
                    .put("memoryIdentity", true);
        }
    }

    private static ObjectNode memory(ObjectNode input) throws Exception {
        phase = "CALLER";
        var props = new MemoryRagProperties();
        props.setSigningSecret(input.required("memory").textValue());
        props.setAuthKeyId(input.required("responseKeyId").textValue());
        props.setAuthSigningSecret(input.required("response").textValue());
        var trusted = new MemoryRagProperties.TrustedCaller();
        trusted.setCallerService("agent-service");
        trusted.setSecret(input.required("agent").textValue());
        props.getTrustedCallers().put("agent-current", trusted);
        var security = new MemoryRagSecurity(props, rpc(RagPrincipalRpcService.class, "auth-service:20881"));
        var read = JSON.treeToValue(input.required("read"), MemoryRagSearchRequest.class);
        var proof = JSON.treeToValue(input.required("proof"), RagAuthEnvelope.class);
        var user = security.verifyCaller(read, read.search().requestId(), proof,
                new RagCredentialContext(input.required("token").textValue()));
        check(user.userId() == input.required("actor").longValue());
        return JSON.createObjectNode().put("verified", true);
    }

    private static RagSearchRequest verify(JsonNode item, ListingRagIdentity identity,
                                           RagCredentialContext credentials, long actor) throws Exception {
        var q = JSON.treeToValue(item.required("request"), RagSearchRequest.class);
        var proof = JSON.treeToValue(item.required("proof"), RagAuthEnvelope.class);
        identity.verifyCaller(q, q.requestId(), RagOperation.SEARCH, proof, credentials);
        check("agent-service".equals(proof.callerService()) && proof.actorMode() == RagActorMode.USER
                && Long.toString(actor).equals(proof.actorId()));
        return q;
    }

    private static ObjectNode listing(ObjectNode input, boolean dbOnly) throws Exception {
        phase = "TLS";
        try (var ds = new SingleConnectionDataSource("jdbc:mysql://mysql:3306/bk_listing?sslMode=REQUIRED"
                + "&connectTimeout=4000&socketTimeout=8000&useUnicode=true&characterEncoding=UTF-8",
                "r01_t05_listing_ro", input.required("reader").textValue(), true)) {
            var connection = ds.getConnection();
            connection.setReadOnly(true);
            connection.setAutoCommit(false);
            var jdbc = new JdbcTemplate(ds);
            check(!jdbc.queryForMap("SHOW SESSION STATUS LIKE 'Ssl_cipher'").get("Value").toString().isBlank());
            check(jdbc.queryForObject("SELECT CURRENT_USER()", String.class)
                    .equals("r01_t05_listing_ro@" + input.required("sourceIp").textValue()));
            phase = "MAPPER";
            var config = new MybatisConfiguration(new Environment("r01", new JdbcTransactionFactory(), ds));
            config.setMapUnderscoreToCamelCase(true);
            config.addMapper(ListingMapper.class);
            var factory = new MybatisSqlSessionFactoryBuilder().build(config);
            try (var session = factory.openSession(false)) {
                var mapper = session.getMapper(ListingMapper.class);
                var converter = new ListingConverter();
                var assembler = new ListingKnowledgeDocumentAssembler();
                var props = new ListingRagProperties();
                var outbox = new ListingRagOutbox(jdbc, mapper, JSON, converter, assembler, props);
                outbox.useSource(new ListingProjectionSource("source.json"));
                // 使用合成源中的编号作为数据范围。只读校验不以评分答案或索引结果补齐字段。
                var ids = new TreeSet<Long>();
                for (var row : JSON.readTree(Path.of("source.json").toFile())) ids.add(row.required("id").longValue());
                check(ids.size() == 120);
                var revisions = outbox.revisions(ids);
                check(revisions.size() == 120);
                var eligible = mapper.selectProspectReadback(ids);
                check(!eligible.isEmpty());
                var result = JSON.createObjectNode().put("tls", true).put("revisions", revisions.size());
                var rows = result.putArray("eligible");
                phase = "PROJECTIONS";
                for (var row : eligible) {
                    check(ids.contains(row.getId()) && row.getDeleted() == 0 && "ON_SALE".equals(row.getStatus()));
                    check(outbox.verifiedSource(row.getId(), revisions.get(row.getId()), row).isPresent());
                    rows.add(row.getId());
                }
                if (!dbOnly) {
                    query(input, props, mapper, outbox, converter, assembler, jdbc, ids, result);
                }
                connection.rollback();
                return result;
            }
        }
    }

    private static void query(ObjectNode input, ListingRagProperties props, ListingMapper mapper, ListingRagOutbox outbox,
                              ListingConverter converter, ListingKnowledgeDocumentAssembler assembler,
                              JdbcTemplate jdbc, Set<Long> ids, ObjectNode result) throws Exception {
        phase = "READER";
        props.setSecret(input.required("signing").textValue());
        props.setAuthResponseKeyId(input.required("responseKeyId").textValue());
        props.setAuthResponseSecret(input.required("response").textValue());
        props.setReadRoleCodes(Set.of("ADMIN", "BROKER"));
        var caller = new ListingRagProperties.TrustedCaller();
        caller.setCallerService("agent-service");
        caller.setSecret(input.required("agent").textValue());
        props.getTrustedCallers().put("agent-current", caller);
        var beans = new StaticListableBeanFactory();
        beans.addBean("principal", rpc(RagPrincipalRpcService.class, "auth-service:20881"));
        var identity = new ListingRagIdentity(props, beans.getBeanProvider(RagPrincipalRpcService.class));
        var grants = new ListingRagGrantService(jdbc, identity, outbox, props);
        long actor = input.required("actor").longValue();
        var credentials = new RagCredentialContext(input.required("token").textValue());
        var principal = identity.requireReader(credentials);
        check(principal.userId() == actor && !principal.versionedAuthorization());
        phase = "FILTERS";
        Set<Long> excluded = new HashSet<>();
        for (var pair : input.required("filtered")) {
            var original = verify(pair, identity, credentials, actor);
            check(excluded.add(RagListingIdFilter.require(original)));
            check(grants.scope(principal, original).requestHash().equals(RagCanonicalHash.requestHash(original)));
        }
        check(excluded.size() == 20 && ids.containsAll(excluded));
        phase = "KEYWORD_GUARD";
        var q = verify(input, identity, credentials, actor);
        // 仅全字段等于固定探针才派发。语义重排、向量和自动降级均不允许。
        check(q.equals(keyword(q.requestId())) && q.requestedMode() == RagSearchMode.KEYWORD);
        var scope = grants.scope(principal, q);
        var service = rpc(RagRetrievalRpcService.class, "rag-service:20898");
        var auth = identity.sign("rag-service", RagOperation.SEARCH, q.requestId(),
                RagCanonicalHash.requestHash(q), RagActorMode.USER, Long.toString(actor), credentials);
        phase = "SEARCH";
        var response = service.search(q, auth, credentials, scope);
        phase = "RESPONSE";
        check(response.contractVersion() == 1 && q.requestId().equals(response.requestId())
                && SPACE.equals(response.spaceId()) && response.requestedMode() == RagSearchMode.KEYWORD
                && response.effectiveMode() == RagSearchMode.KEYWORD && !response.degraded()
                && response.failedStages().isEmpty() && !response.candidates().isEmpty()
                && response.candidates().size() <= q.candidateLimit());
        check(response.stageStats().stream().map(RagStageStats::stage).toList().equals(List.of(RagStage.KEYWORD, RagStage.FUSION)));
        var hits = result.putArray("returned");
        for (var hit : response.candidates()) {
            long id = Long.parseLong(hit.sourceId());
            check(ids.contains(id) && "LISTING".equals(hit.sourceType()) && RagDocumentIds.listing(id).equals(hit.documentId())
                    && hit.sources().equals(List.of(RagRecallMode.KEYWORD)) && hit.keywordScore() != null
                    && hit.vectorScore() == null && hit.rawRerankScore() == null);
            hits.addObject().put("id", id).put("rev", hit.projectionVersion());
        }
        phase = "DOMAIN";
        var current = identity.requireReader(credentials);
        check(current.userId() == actor && !current.versionedAuthorization());
        var facade = new ListingRagFacade(identity, grants, beans.getBeanProvider(RagRetrievalRpcService.class),
                mapper, converter, assembler, outbox);
        var search = new RagListingSearchRequest(1, q.requestId(), q.query(), null, null, null, null, null, null, 100, null, 100);
        // 公开入口固定双路加重排。测试层只调用原版回查段，避免改变候选制品或替换任何检索结果。
        var latest = ListingRagFacade.class.getDeclaredMethod("latest", List.class, AuthRagPrincipal.class,
                RagListingSearchRequest.class, Long.class);
        check(latest.trySetAccessible());
        var matches = (List<?>) latest.invoke(facade, response.candidates(), current, search, null);
        check(!matches.isEmpty());
        var accepted = result.putArray("readback");
        for (var item : matches) {
            var match = (RagListingMatch) item;
            accepted.addObject().put("id", match.listing().id()).put("rev", match.candidate().projectionVersion());
        }
        result.put("requestId", q.requestId()).put("requestHash", auth.requestHash()).put("filteredVerified", excluded.size());
        result.set("stats", JSON.valueToTree(response.stageStats()));
    }

    public static void main(String[] args) {
        var output = System.out;
        var muted = new PrintStream(OutputStream.nullOutputStream());
        System.setOut(muted);
        System.setErr(muted);
        try {
            String role = args[0];
            APP.setName(switch (role) {
                case "agent" -> "agent-service";
                case "memory" -> "memory-service";
                case "listing", "db" -> "listing-master-service";
                default -> throw new IllegalArgumentException();
            });
            APP.setQosEnable(false);
            APP.setRegisterConsumer(false);
            var data = (ObjectNode) JSON.readTree(System.in);
            var answer = switch (role) {
                case "agent" -> agent(data);
                case "memory" -> memory(data);
                default -> listing(data, role.equals("db"));
            };
            output.println("R01_READ " + JSON.writeValueAsString(answer.put("pid", ProcessHandle.current().pid())));
            System.exit(0);
        } catch (Throwable failure) {
            // 只输出阶段和枚举，不输出可能携带请求详情的异常文本或业务数据。
            var reason = failure;
            while (reason.getCause() != null && reason != reason.getCause()) reason = reason.getCause();
            String kind = reason instanceof RagException error ? error.code().name() : reason.getClass().getSimpleName();
            if (reason instanceof java.sql.SQLException sql) kind += "_" + sql.getErrorCode();
            output.println("R01_READ {\"error\":\"" + phase + "_" + kind + "\"}");
            System.exit(1);
        }
    }
}
