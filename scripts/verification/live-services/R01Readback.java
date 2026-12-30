package com.bkanent.listing.rag;

import com.bkanent.common.rag.*;
import com.bkanent.common.rpc.*;
import com.bkanent.listing.config.ListingRagProperties;
import com.bkanent.listing.converter.ListingConverter;
import com.bkanent.listing.mapper.ListingMapper;
import com.bkanent.listing.search.ListingKnowledgeDocumentAssembler;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.fasterxml.jackson.databind.*;
import org.apache.dubbo.config.*;
import org.apache.ibatis.mapping.Environment;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import java.io.*;
import java.net.URI;
import java.net.http.*;
import java.sql.*;
import java.time.Duration;
import java.util.*;

/** 仅复放已实测的有序提示，保留候选原版门面、授权 RPC、MyBatis、修订表和正文组装。 */
public final class R01Readback {
    static final ObjectMapper JSON = new ObjectMapper();
    static final PrintStream OUT = System.out;
    static final List<String> trace = new ArrayList<>();
    static String phase;
    static int reads;

    static void check(boolean ok) {
        if (!ok) throw new IllegalStateException();
    }

    static Connection open() throws Exception {
        var c = DriverManager.getConnection("jdbc:mysql://mysql:3306/bk_listing?sslMode=REQUIRED"
                + "&connectTimeout=4000&socketTimeout=8000&useUnicode=true&characterEncoding=UTF-8",
                "r01_t05_listing_ro", System.getenv("MYSQL_PASSWORD"));
        c.setReadOnly(true);
        var db = new JdbcTemplate(new SingleConnectionDataSource(c, true));
        check(db.queryForObject("SELECT CURRENT_USER()", String.class).equals("r01_t05_listing_ro@172.24.0.204"));
        check(!db.queryForMap("SHOW SESSION STATUS LIKE 'Ssl_cipher'").get("Value").toString().isBlank());
        return c;
    }

    static ListingMapper mapper(Connection c) {
        var ds = new SingleConnectionDataSource(c, true);
        var config = new MybatisConfiguration(new Environment("r01", new SpringManagedTransactionFactory(), ds));
        config.setMapUnderscoreToCamelCase(true);
        config.addMapper(ListingMapper.class);
        return new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(config)).getMapper(ListingMapper.class);
    }

    static void logout(String token) {
        try {
            var request = HttpRequest.newBuilder(URI.create("http://auth-service:9101/auth/logout"))
                    .timeout(Duration.ofSeconds(6)).header("Authorization", "Bearer " + token)
                    .POST(HttpRequest.BodyPublishers.noBody()).build();
            var result = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofByteArray());
            check(result.statusCode() == 200 && JSON.readTree(result.body()).required("success").asBoolean());
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
    }

    static void exercise(JsonNode input, RagPrincipalRpcService principal, String mode) throws Exception {
        phase = mode;
        trace.clear();
        reads = 0;
        var sample = JSON.treeToValue(input.required("retrieval"), RagSearchResponse.class);
        check(sample.candidates().size() == 5 && !sample.degraded() && sample.failedStages().isEmpty());
        var actor = input.required("actor").asLong();
        String token = input.required("token").asText();
        var credentials = new RagCredentialContext(token);
        var beans = new StaticListableBeanFactory();
        RagPrincipalRpcService observed = (creds, envelope) -> {
            reads++;
            return principal.resolveRagPrincipal(creds, envelope);
        };
        beans.addBean("auth", observed);
        var props = new ListingRagProperties();
        props.setSecret(System.getenv("LISTING_RAG_RPC_SECRET"));
        props.setAuthResponseKeyId(System.getenv("AUTH_RAG_RPC_RESPONSE_KEY_ID"));
        props.setAuthResponseSecret(System.getenv("AUTH_RAG_RPC_RESPONSE_SECRET"));
        props.setReadRoleCodes(Set.of("ADMIN", "BROKER"));
        var identity = new ListingRagIdentity(props, beans.getBeanProvider(RagPrincipalRpcService.class));
        try (var control = open(); var read = open()) {
            var mapper = mapper(read);
            var jdbc = new JdbcTemplate(new SingleConnectionDataSource(control, true));
            var converter = new ListingConverter();
            var assembler = new ListingKnowledgeDocumentAssembler();
            var outbox = new ListingRagOutbox(jdbc, mapper, JSON, converter, assembler, props);
            outbox.useSource(new ListingProjectionSource("/app/source.json"));
            var grants = new ListingRagGrantService(jdbc, identity, outbox, props);
            RagRetrievalRpcService replay = (q, auth, creds, scope) -> {
                check(trace.size() < 2 && !trace.contains(q.requestId())
                        && scope.requestHash().equals(RagCanonicalHash.requestHash(q))
                        && q.recall().keywordCandidates() == (trace.isEmpty() ? 100 : 150)
                        && q.recall().vectorCandidates().equals(q.recall().keywordCandidates()));
                trace.add(q.requestId());
                var hints = new ArrayList<>(sample.candidates());
                // 第一轮仅改变一条提示的版本，不改业务真源、索引或原始回执。
                if (mode.equals("REFILL") && trace.size() == 1) {
                    var c = hints.get(0);
                    hints.set(0, new RagCandidate(c.documentId(), c.sourceType(), c.sourceId(), c.content(),
                            c.projectionVersion()+1, c.schemaVersion(), c.sources(), c.keywordScore(), c.vectorScore(),
                            c.fusionScore(), c.rawRerankScore(), c.relevanceScore(), c.scoreKind(), c.scoringVersion(), c.metadata()));
                }
                if (mode.equals("SQL_DOWN")) {
                    try {
                        read.close();
                        check(read.isClosed());
                    } catch (SQLException failure) {
                        throw new IllegalStateException(failure);
                    }
                }
                if (mode.equals("REVOKE")) logout(token);
                return new RagSearchResponse(1, q.requestId(), q.spaceId(), sample.strategyVersion(),
                        sample.requestedMode(), sample.effectiveMode(), false, List.of(), hints, List.of());
            };
            beans.addBean("controlledReplay", replay);
            var facade = new ListingRagFacade(identity, grants, beans.getBeanProvider(RagRetrievalRpcService.class),
                    mapper, converter, assembler, outbox);
            var search = new RagListingSearchRequest(1, UUID.randomUUID().toString(), input.required("query").asText(),
                    null, null, null, null, null, null, 100, 100, 5);
            String outcome;
            try {
                var result = facade.search(search, credentials, Long.toString(actor));
                check(mode.equals("REFILL") && trace.size() == 2 && reads == 3
                        && result.matches().size() == 5 && result.retrieval().candidates().equals(sample.candidates()));
                outcome = "MATCH_5";
            } catch (RagException failure) {
                OUT.println("REJECT " + mode + " " + failure.code());
                check(trace.size() == 1 && reads == 2 && (mode.equals("SQL_DOWN")
                        ? failure.code() == RagErrorCode.DEPENDENCY_UNAVAILABLE && read.isClosed()
                        : mode.equals("REVOKE") && failure.code() == RagErrorCode.AUTHENTICATION_FAILED));
                outcome = failure.code().name();
            }
            OUT.println("RESULT " + mode + " " + outcome + " " + reads + " " + String.join(" ", trace));
        }
    }

    public static void main(String[] args) {
        System.setOut(new PrintStream(OutputStream.nullOutputStream()));
        System.setErr(System.out);
        try {
            var input = JSON.readTree(System.in);
            var ref = new ReferenceConfig<RagPrincipalRpcService>();
            var app = new ApplicationConfig("listing-master-service");
            app.setQosEnable(false);
            ref.setApplication(app);
            ref.setRegistry(new RegistryConfig("N/A"));
            ref.setInterface(RagPrincipalRpcService.class);
            ref.setUrl("dubbo://auth-service:20881?serialization=fastjson2ctor&prefer.serialization=fastjson2ctor");
            ref.setInjvm(false);
            ref.setRetries(0);
            ref.setTimeout(8000);
            var principal = ref.get();
            for (String mode : List.of("REFILL", "SQL_DOWN", "REVOKE")) exercise(input, principal, mode);
            OUT.println("VERIFIED");
        } catch (Throwable e) {
            for (Throwable t=e; t!=null; t=t.getCause()) OUT.println("ERROR " + phase + " " + t.getClass().getSimpleName());
        }
        OUT.flush();
        System.exit(0);
    }
}
