package com.bkanent.agent.workflow;

import static com.bkanent.agent.workflow.SupervisedDraftCoordinator.READ_LISTING;
import static com.bkanent.agent.workflow.SupervisedDraftCoordinator.REVIEW;
import static com.bkanent.agent.workflow.SupervisedDraftCoordinator.WRITE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.verifyNoInteractions;

import com.bkanent.agent.authorization.LocalDraftBoundAuthorization;
import com.bkanent.agent.client.SupervisedWorkflowTransport;
import com.bkanent.agent.orchestration.OrchestrationStore;
import com.bkanent.agent.stream.SessionStreamService;
import com.bkanent.common.a2a.workflow.MarketingSaveLineage;
import com.bkanent.common.a2a.workflow.MarketingRecoveryInventoryProof;
import com.bkanent.common.authz.AuthzContract;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;

class SupervisedDraftRecoveryHandoffEvidenceTest {
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-12T08:00:00Z"), ZoneOffset.UTC);
    private static final String OWNER = "41";
    private static final String ADMIN = "99";
    private static final String HASH = "a".repeat(64);

    @Test
    void signedPersonalRecoveryUsesOriginalCommandAndLeaseButDoesNotProveOriginalDepartment() throws Exception {
        String probePort = System.getenv("BK_RECOVERY_EVIDENCE_MYSQL_PORT");
        boolean nativeDb = probePort != null && !probePort.isBlank();
        EmbeddedDatabase h2 = nativeDb ? null : new EmbeddedDatabaseBuilder().generateUniqueName(true)
                .setType(EmbeddedDatabaseType.H2).addScript("classpath:workflow/supervised-draft-fixture.sql").build();
        try {
            var data = nativeDb ? isolatedMysql(probePort) : h2;
            var jdbc = new JdbcTemplate(data);
            if (nativeDb) {
                assertThat(jdbc.queryForObject("SELECT nonce FROM bk_recovery_evidence_probe", String.class))
                        .isEqualTo(System.getenv("BK_RECOVERY_EVIDENCE_MYSQL_MARKER"));
            }
            assertThat(count(jdbc, "agent_supervised_draft_workflow")).isZero();
            seed(jdbc, "fixture-owner-released", OWNER, WRITE, false, null, 0);
            seed(jdbc, "fixture-owner-expired", OWNER, WRITE, false,
                    "00000000-0000-0000-0000-000000000041", CLOCK.millis());
            seed(jdbc, "fixture-owner-live", OWNER, WRITE, false,
                    "00000000-0000-0000-0000-000000000042", CLOCK.millis() + 1);
            seed(jdbc, "fixture-owner-complete", OWNER, WRITE, true, null, 0);
            seed(jdbc, "fixture-owner-review", OWNER, REVIEW, false, null, 0);
            seed(jdbc, "fixture-foreign", "42", WRITE, false, null, 0);
            var json = new ObjectMapper();
            var store = new SupervisedDraftStore(jdbc, json, new DataSourceTransactionManager(data));
            var transport = mock(SupervisedWorkflowTransport.class);
            var stream = mock(SessionStreamService.class);
            var coordinator = new SupervisedDraftCoordinator(store, new OrchestrationStore(jdbc, json),
                    json, transport, stream, CLOCK);
            KeyPair key = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
            var inDepartment8 = sign(key, OWNER, 11L, 8L, READ_LISTING, WRITE);
            var inDepartment9 = sign(key, OWNER, 11L, 9L, READ_LISTING, WRITE);
            var reviewer = sign(key, OWNER, 11L, 8L, READ_LISTING, REVIEW);
            var admin = sign(key, ADMIN, 11L, 8L, READ_LISTING, WRITE);
            List<JsonNode> original;
            try (var ignored = inDepartment8.open("fixture-ingress", "fixture-read-eight", HASH)) {
                original = coordinator.recoverable(OWNER, 1, 20);
                assertThat(ids(original)).containsExactly("fixture-owner-expired", "fixture-owner-released");
                assertThat(original).allSatisfy(row -> {
                    assertThat(row.size()).isEqualTo(3);
                    assertThat(row.path("status").asText()).isEqualTo("RECOVERY_REQUIRED");
                    assertThat(row.path("updatedAt").asText()).isEqualTo(CLOCK.instant().toString());
                });
            }
            try (var ignored = inDepartment9.open("fixture-ingress", "fixture-read-nine", HASH)) {
                // 同一人换了当前签名部门，原记录不变；本人能看不等于已证明它属于新部门。
                assertThat(coordinator.recoverable(OWNER, 1, 20)).isEqualTo(original);
            }
            try (var ignored = reviewer.open("fixture-ingress", "fixture-read-review", HASH)) {
                assertThat(ids(coordinator.recoverable(OWNER, 1, 20))).containsExactly("fixture-owner-review");
            }
            try (var ignored = admin.open("fixture-ingress", "fixture-read-admin", HASH)) {
                assertThat(assertThrows(AuthzException.class, () -> coordinator.recoverable(OWNER, 1, 20)).code())
                        .isEqualTo(AuthzErrorCode.AUTHENTICATION_FAILED);
                assertThat(coordinator.recoverable(ADMIN, 1, 20)).isEmpty();
            }
            try (var ignored = inDepartment8.open("fixture-ingress", "fixture-after-finish", HASH)) {
                // 使用合成事务模拟另一个执行者完成；读接口从未发送或重试原命令。
                new TransactionTemplateForFixture(data).finish(jdbc);
                assertThat(ids(coordinator.recoverable(OWNER, 1, 20))).containsExactly("fixture-owner-expired");
            }
            verifyNoInteractions(transport, stream);
            assertThat(count(jdbc, "agent_supervised_draft_command")).isEqualTo(6);
            assertThat(count(jdbc, "agent_supervised_draft_exchange")).isZero();
            if (nativeDb) System.out.println("HANDOFF_RECOVERY_MYSQL_PERSONAL_SCOPE_ONLY_OK");
        } finally {
            if (h2 != null) h2.shutdown();
        }
    }

    @Test
    void signedAdmissionWritesOneImmutableOriginWithoutBackfillingOldCommands() throws Exception {
        String probePort = System.getenv("BK_RECOVERY_EVIDENCE_MYSQL_PORT");
        boolean nativeDb = probePort != null && !probePort.isBlank();
        EmbeddedDatabase h2 = nativeDb ? null : new EmbeddedDatabaseBuilder().generateUniqueName(true)
                .setType(EmbeddedDatabaseType.H2).addScript("classpath:workflow/supervised-draft-fixture.sql").build();
        var pool = Executors.newSingleThreadExecutor();
        var admitted = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        try {
            var data = nativeDb ? isolatedMysql(probePort) : h2;
            var jdbc = new JdbcTemplate(data);
            if (nativeDb) {
                assertThat(jdbc.queryForObject("SELECT nonce FROM bk_recovery_evidence_probe", String.class))
                        .isEqualTo(System.getenv("BK_RECOVERY_EVIDENCE_MYSQL_MARKER"));
            }
            assertThat(count(jdbc, "agent_supervised_draft_command_origin")).isZero();
            var json = new ObjectMapper();
            var store = new SupervisedDraftStore(jdbc, json, new DataSourceTransactionManager(data));
            var transport = mock(SupervisedWorkflowTransport.class);
            var stream = mock(SessionStreamService.class);
            var hashes = new OrchestrationStore(jdbc, json);
            var coordinator = new SupervisedDraftCoordinator(store, hashes, json, transport, stream, CLOCK);
            when(transport.configured()).thenReturn(true);
            when(transport.exchange(anyString(), anyString(), anyString(), anyString(), any())).thenAnswer(call -> {
                JsonNode outbound = call.getArgument(4);
                assertThat(outbound.path("kind").asText()).isEqualTo("REQUEST");
                if ("fixture-origin-concurrent".equals(outbound.path("workflowId").asText())) {
                    admitted.countDown();
                    assertThat(finish.await(12, TimeUnit.SECONDS)).isTrue();
                }
                return failedResponse(json, outbound);
            });
            KeyPair key = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
            var oldDept = sign(key, OWNER, 11L, 8L, READ_LISTING, WRITE);
            var newDept = sign(key, OWNER, 11L, 9L, READ_LISTING, WRITE);
            var noDept = new LocalDraftBoundAuthorization(key, OWNER, "fixture-session", List.of(READ_LISTING, WRITE),
                    Map.of(AuthzContract.COMPANY_IDENTITY, 11L));
            var save = (ObjectNode) json.readTree("""
                    {"type":"SAVE","title":"合成标题","body":"合成正文","listingRef":{"sourceSystem":"legacy-local","sourceId":"21"}}
                    """);
            String run = "fixture-origin-concurrent", request = "fixture-origin-command";
            var first = pool.submit(() -> invoke(coordinator, hashes, oldDept, run, request, save));
            assertThat(admitted.await(12, TimeUnit.SECONDS)).isTrue();
            // 同一运行和请求已原子提交；另一部门的并发重放不能把组织改成自己的。
            var origin = readOrigin(jdbc, run, request);
            assertThat(origin).isEqualTo(new Origin(OWNER, 11, 8, 1, 0, CLOCK.millis()));
            assertThat(assertThrows(IllegalStateException.class,
                    () -> invoke(coordinator, hashes, newDept, run, request, save)).getMessage()).isEqualTo("DRAFT_COMMAND_BUSY");
            finish.countDown();
            var result = first.get(12, TimeUnit.SECONDS);
            assertThat(result.path("status").asText()).isEqualTo("FAILED");
            assertThat(invoke(coordinator, hashes, newDept, run, request, save)).isEqualTo(result);
            assertThat(readOrigin(jdbc, run, request)).isEqualTo(origin);
            assertThat(count(jdbc, "agent_supervised_draft_command_origin")).isOne();

            String legacy = "fixture-origin-no-dept";
            var legacyResult = invoke(coordinator, hashes, noDept, legacy, request, save);
            assertThat(legacyResult.path("status").asText()).isEqualTo("FAILED");
            assertThat(invoke(coordinator, hashes, newDept, legacy, request, save)).isEqualTo(legacyResult);
            assertThat(count(jdbc, "agent_supervised_draft_command_origin")).isOne();

            var forged = save.deepCopy().put("departmentId", 99);
            assertThat(assertThrows(IllegalArgumentException.class,
                    () -> invoke(coordinator, hashes, newDept, "fixture-origin-input", request, forged)).getMessage())
                    .isEqualTo("INVALID_DRAFT_COMMAND");
            when(transport.configured()).thenReturn(false);
            // 即使执行到插入原命令和证据，只要准入未完成，两者一并回滚。
            assertThat(assertThrows(AuthzException.class,
                    () -> invoke(coordinator, hashes, oldDept, "fixture-origin-rollback", request, save)).code())
                    .isEqualTo(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
            assertThat(count(jdbc, "agent_supervised_draft_workflow")).isEqualTo(2);
            assertThat(count(jdbc, "agent_supervised_draft_command")).isEqualTo(2);
            assertThat(count(jdbc, "agent_supervised_draft_command_origin")).isOne();
            assertThat(count(jdbc, "agent_supervised_draft_exchange")).isEqualTo(2);
            if (nativeDb) System.out.println("HANDOFF_NEW_COMMAND_ORIGIN_MYSQL_ATOMIC_OK");
        } finally {
            finish.countDown();
            pool.shutdownNow();
            if (h2 != null) h2.shutdown();
        }
    }

    @Test
    void nativeAgentKeepsOriginalContinuationWhenMarketingSavedButResponseWasLost() throws Exception {
        String port = System.getenv("BK_RECOVERY_EVIDENCE_MYSQL_PORT");
        String bridge = System.getenv("BK_SAVE_LINEAGE_BRIDGE_DIR");
        org.junit.jupiter.api.Assumptions.assumeTrue(port != null && bridge != null);
        var dir = Path.of(bridge);
        var data = isolatedMysql(port);
        var jdbc = new JdbcTemplate(data);
        assertThat(jdbc.queryForObject("SELECT nonce FROM bk_recovery_evidence_probe", String.class))
                .isEqualTo(System.getenv("BK_RECOVERY_EVIDENCE_MYSQL_MARKER"));
        var json = new ObjectMapper();
        var store = new SupervisedDraftStore(jdbc, json, new DataSourceTransactionManager(data));
        var transport = mock(SupervisedWorkflowTransport.class);
        var stream = mock(SessionStreamService.class);
        var hashes = new OrchestrationStore(jdbc, json);
        var coordinator = new SupervisedDraftCoordinator(store, hashes, json, transport, stream, CLOCK);
        when(transport.configured()).thenReturn(true);
        String run = "handoff-save-bridge", request = "handoff-save-original";
        var received = new java.util.concurrent.atomic.AtomicReference<MarketingSaveLineage.MarketingSave>();
        var exchanges = new java.util.concurrent.atomic.AtomicInteger();
        when(transport.exchange(anyString(), anyString(), anyString(), anyString(), any())).thenAnswer(call -> {
            JsonNode outbound = call.getArgument(4);
            int observed = exchanges.incrementAndGet();
            if (observed == 1) {
                assertThat(outbound.path("kind").textValue()).isEqualTo("REQUEST");
                writeBridge(dir.resolve("root.json"), outbound);
                return awaitBridge(json, dir.resolve("waiting.json"));
            }
            if (observed == 2) {
                assertThat(outbound.path("targetAgent").textValue()).isEqualTo("listing-agent");
                var response = (ObjectNode) failedResponse(json, outbound);
                response.put("sourceAgent", "listing-agent").put("status", "SUCCEEDED");
                var result = response.putObject("payload").put("status", "AVAILABLE");
                result.putObject("snapshot").put("listingId", "21").put("listingVersion", "listing-v1")
                        .put("contentHash", HASH).put("listingStatus", "ON_SALE").put("askingPriceYuan", "3200000.00")
                        .put("observedAt", CLOCK.instant().toString())
                        .putObject("facts").put("title", "样本").put("layout", "两居").put("areaSquareMetres", "90.25");
                return response;
            }
            // Marketing 确实处理了原 RESUME_DOMAIN；仅模拟回包丢失，不执行另一份业务请求。
            assertThat(observed).isEqualTo(3);
            assertThat(outbound.path("kind").textValue()).isEqualTo("RESUME_DOMAIN");
            writeBridge(dir.resolve("resume.json"), outbound);
            received.set(json.treeToValue(awaitBridge(json, dir.resolve("marketing-proof.json")),
                    MarketingSaveLineage.MarketingSave.class));
            throw new SupervisedWorkflowTransport.TransportException();
        });
        // 两端都已启动才打开首个短时鉴权请求，编译与启动等待不占业务凭据窗口。
        var ready = dir.resolve("marketing-bridge-ready");
        for (int attempt = 0; attempt < 1800 && !Files.exists(ready); attempt++) Thread.sleep(200);
        assertThat(json.readTree(ready.toFile()).textValue()).isEqualTo("ready");
        KeyPair key = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var signed = sign(key, OWNER, 11L, 8L, READ_LISTING, WRITE);
        var input = json.readTree("""
                {"type":"SAVE","title":"合成标题","body":"合成正文","listingRef":{"sourceSystem":"legacy-local","sourceId":"21"}}
                """);
        var result = invoke(coordinator, hashes, signed, run, request, input);
        assertThat(result.path("status").textValue()).isEqualTo("RECOVERY_REQUIRED");
        assertThat(result.at("/failure/code").textValue()).isEqualTo("DRAFT_TRANSPORT_UNKNOWN");
        var pending = store.readSaveLineage(OWNER, 11, 8, run, request).orElseThrow();
        assertThat(pending.accepted()).isNull();
        assertThat(MarketingSaveLineage.compare(pending, received.get()))
                .isEqualTo(MarketingSaveLineage.Result.SAVED_AGENT_OUTCOME_UNKNOWN);
        assertThat(store.readSaveLineage(OWNER, 11, 9, run, request)).isEmpty();
        assertThat(store.readSaveLineage("42", 11, 8, run, request)).isEmpty();
        assertThat(store.readSaveLineage(OWNER, 11, 8, run, "other-request")).isEmpty();
        assertThat(MarketingSaveLineage.compare(pending, null)).isEqualTo(MarketingSaveLineage.Result.UNPROVEN);
        assertThat(exchanges.get()).isEqualTo(3);
        verifyNoInteractions(stream);
        System.out.println("HANDOFF_AGENT_EXACT_SAVE_UNKNOWN_RESULT_OK");
        if ("1".equals(System.getenv("BK_SIGNED_RECOVERY_INVENTORY_ONLY"))) {
            // 新建隔离待核命令作为对照；不恢复、重发或探测已有命令。
            org.mockito.Mockito.doAnswer(call -> { throw new SupervisedWorkflowTransport.TransportException(); })
                    .when(transport).exchange(anyString(), anyString(), anyString(), anyString(), any());
            assertThat(invoke(coordinator, hashes, signed, "handoff-save-no-result", "handoff-save-second", input)
                    .path("status").textValue()).isEqualTo("RECOVERY_REQUIRED");
            var differentScope = sign(key, OWNER, 11L, 9L, READ_LISTING, WRITE);
            assertThat(invoke(coordinator, hashes, differentScope, "handoff-save-other-org", "handoff-save-third", input)
                    .path("status").textValue()).isEqualTo("RECOVERY_REQUIRED");
            seed(jdbc, "handoff-legacy", OWNER, WRITE, false, null, 0);
            seed(jdbc, "handoff-scope-review", OWNER, REVIEW, false, null, 0);
            var reviewRow = store.find(OWNER, "handoff-scope-review", false);
            store.insertCommandOrigin(reviewRow, "fixture-command-handoff-scope-review", 11, 8, 1, 0, CLOCK.millis());
            exerciseDecision(dir, json, jdbc, store, coordinator, hashes, transport, key, input, false, false);
            exerciseDecision(dir, json, jdbc, store, coordinator, hashes, transport, key, input, true, false);
            exerciseDecision(dir, json, jdbc, store, coordinator, hashes, transport, key, input, true, true);
            var serviceKey = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
            writeBridge(dir.resolve("agent-recovery-key"), ServiceIdentityCrypto.encodePublicKey(serviceKey.getPublic()));
            var marketKey = ServiceIdentityCrypto.decodePublicKey(Files.readString(awaitFile(dir.resolve("marketing-recovery-key"))));
            var requestProof = json.readValue(awaitFile(dir.resolve("recovery-request.json")).toFile(),
                    MarketingRecoveryInventoryProof.RequestProof.class);
            var source = new MarketingRecoveryInventorySource(jdbc, json, Clock.systemUTC(), "bridge-marketing",
                    marketKey, "bridge-agent", serviceKey.getPrivate());
            var verified = source.observe(requestProof);
            assertThat(verified.response().candidates()).extracting(candidate -> candidate.origin().run())
                    .containsExactly("handoff-save-bridge", "handoff-save-no-result");
            assertThat(verified.response().notClassifiable()).isOne();
            assertThat(verified.response().returns()).extracting(candidate -> candidate.origin().run())
                    .containsExactly("handoff-approve-bridge", "handoff-keep-bridge", "handoff-return-bridge");
            assertThat(verified.response().returns().get(0).completion()).isNotNull();
            assertThat(verified.response().returns().get(1).price()).isNotNull();
            assertThat(verified.response().returns().get(2).completion()).isNull();
            writeBridge(dir.resolve("recovery-response.json"), json.writeValueAsString(verified));
            var boardRequest=json.readValue(awaitFile(dir.resolve("recovery-board-request.json")).toFile(),
                    MarketingRecoveryInventoryProof.RequestProof.class);
            assertThat(boardRequest.request().scope().operator()).isEqualTo(98);
            assertThat(boardRequest.request().nonce()).isNotEqualTo(requestProof.request().nonce());
            var boardObservation=source.observe(boardRequest);
            assertThat(boardObservation.response().candidates()).hasSize(2);
            assertThat(boardObservation.response().notClassifiable()).isOne();
            writeBridge(dir.resolve("recovery-board-response.json"),json.writeValueAsString(boardObservation));
            if ("1".equals(System.getenv("BK_FULL_AGENT_INFLIGHT_ENUM"))) {
                for (var phase:List.of("unknown","no-receipt","exact","receipt-drift","lease","empty")) {
                    var scoped=json.readValue(awaitFile(dir.resolve("inflight-"+phase+".request")).toFile(),
                            MarketingRecoveryInventoryProof.RequestProof.class);
                    if (phase.equals("no-receipt")) jdbc.update("""
                            UPDATE agent_supervised_draft_workflow SET active_request_id=NULL
                            WHERE run_id IN ('handoff-legacy','handoff-scope-review')
                            """);
                    if (phase.equals("exact")) jdbc.update("""
                            UPDATE agent_supervised_draft_workflow SET active_request_id=NULL WHERE run_id='handoff-save-no-result'
                            """);
                    if (phase.equals("lease")) jdbc.update("""
                            UPDATE agent_supervised_draft_workflow SET lease_token=?,lease_until_ms=? WHERE run_id='handoff-save-bridge'
                            """,java.util.UUID.randomUUID().toString(),System.currentTimeMillis()+60000);
                    if (phase.equals("empty")) jdbc.update("""
                            UPDATE agent_supervised_draft_workflow SET lease_token=NULL,lease_until_ms=0,active_request_id=NULL
                            WHERE run_id IN ('handoff-save-bridge','handoff-approve-bridge','handoff-keep-bridge','handoff-return-bridge')
                            """);
                    var isolated=source.observeOriginalInFlight(scoped);
                    assertThat(isolated.coverage()).isEqualTo(switch(phase) {
                        case "unknown","lease" -> MarketingRecoveryInventoryProof.ReviewCoverage.UNPROVEN;
                        case "empty" -> MarketingRecoveryInventoryProof.ReviewCoverage.PROVEN_EMPTY;
                        default -> MarketingRecoveryInventoryProof.ReviewCoverage.EXACT_ITEMS;
                    });
                    if (phase.equals("exact")) assertThat(isolated.items()).extracting(MarketingRecoveryInventoryProof.InFlightItem::action)
                            .containsExactlyInAnyOrder(MarketingRecoveryInventoryProof.InFlightAction.values());
                    String wire=json.writeValueAsString(isolated);
                    assertThat(wire).doesNotContain("handoff-save","handoff-return","fixture-session","handoff-approve","handoff-keep");
                    writeBridge(dir.resolve("inflight-"+phase+".response"),wire);
                    var exactPrivate=json.readValue(awaitFile(dir.resolve("inflight-"+phase+".legacy-request")).toFile(),
                            MarketingRecoveryInventoryProof.RequestProof.class);
                    writeBridge(dir.resolve("inflight-"+phase+".legacy-response"),json.writeValueAsString(source.observe(exactPrivate)));
                }
                // 仅合成夹具恢复原在途形态，供同一份真实MySQL的原有冷对账继续核实全部原事实。
                jdbc.update("""
                        UPDATE agent_supervised_draft_workflow SET active_request_id=CASE run_id
                            WHEN 'handoff-legacy' THEN 'fixture-command-handoff-legacy'
                            WHEN 'handoff-scope-review' THEN 'fixture-command-handoff-scope-review'
                            WHEN 'handoff-save-no-result' THEN 'handoff-save-second'
                            WHEN 'handoff-save-bridge' THEN 'handoff-save-original'
                            WHEN 'handoff-approve-bridge' THEN 'handoff-approve-original'
                            WHEN 'handoff-keep-bridge' THEN 'handoff-keep-original'
                            WHEN 'handoff-return-bridge' THEN 'handoff-return-original' END
                        WHERE run_id IN ('handoff-legacy','handoff-scope-review','handoff-save-no-result','handoff-save-bridge',
                            'handoff-approve-bridge','handoff-keep-bridge','handoff-return-bridge')
                        """);
                System.out.println("HANDOFF_AGENT_INFLIGHT_COMPLETE_SOURCE_EXACT_ANONYMOUS_OK");
            }
            assertThat(count(jdbc, "agent_supervised_draft_command")).isEqualTo(15);
            assertThat(count(jdbc, "agent_supervised_draft_exchange")).isEqualTo(21);
            System.out.println("HANDOFF_AGENT_ORIGINAL_SCOPE_RECOVERY_INVENTORY_OK");
        }
    }

    private static void exerciseDecision(Path dir, ObjectMapper json, JdbcTemplate jdbc, SupervisedDraftStore store,
                                       SupervisedDraftCoordinator coordinator, OrchestrationStore hashes,
                                       SupervisedWorkflowTransport transport, KeyPair key, JsonNode save, boolean approve, boolean priced) throws Exception {
        var signed = sign(key, OWNER, 11, 8, READ_LISTING, WRITE, REVIEW);
        String name = priced ? "keep" : approve ? "approve" : "return";
        String prefix = "handoff-" + name;
        String run = prefix + "-bridge";
        int finalCall = priced ? 10 : approve ? 7 : 5;
        var exchanged = new java.util.concurrent.atomic.AtomicInteger();
        org.mockito.Mockito.doAnswer(call -> {
            JsonNode outbound = call.getArgument(4);
            int n = exchanged.incrementAndGet();
            if (n == 2 || approve && n == 6 || priced && n == 9) {
                var response = (ObjectNode) failedResponse(json, outbound);
                response.put("sourceAgent", "listing-agent").put("status", "SUCCEEDED");
                response.putObject("payload").put("status", "AVAILABLE").putObject("snapshot").put("listingId", "21")
                        .put("listingVersion", priced && n > 2 ? "listing-v2" : "listing-v1")
                        .put("contentHash", HASH).put("listingStatus", "ON_SALE")
                        .put("askingPriceYuan", priced && n > 2 ? "3300000.00" : "3200000.00").put("observedAt", CLOCK.instant().toString())
                        .putObject("facts").put("title", "样本").put("layout", "两居").put("areaSquareMetres", "90.25");
                return response;
            }
            writeBridge(dir.resolve(name + "-in-" + n), outbound);
            var received = awaitBridge(json, dir.resolve(name + "-out-" + n));
            if (n == finalCall) {
                if (approve) assertThat(received.path("status").textValue()).isEqualTo("SUCCEEDED");
                else assertThat(received.at("/payload/code").textValue()).isEqualTo("DRAFT_RETURNED");
                throw new SupervisedWorkflowTransport.TransportException();
            }
            return received;
        }).when(transport).exchange(anyString(), anyString(), anyString(), anyString(), any());
        var saved = invoke(coordinator, hashes, signed, run, prefix + "-prepare", save);
        assertThat(saved.path("status").textValue()).isEqualTo("SAVED");
        var submit = json.createObjectNode().put("type", "SUBMIT");
        submit.set("draft", saved.at("/draft/ref"));
        submit.putArray("selectedAssets");
        var waiting = invoke(coordinator, hashes, signed, run, prefix + "-submit", submit);
        assertThat(waiting.path("status").textValue()).isEqualTo("WAITING_HUMAN");
        var decide = json.createObjectNode().put("type", "DECIDE").put("approvalId", waiting.path("approvalId").textValue())
                .put("decision", approve ? "APPROVE" : "RETURN_FOR_CHANGES");
        var sourceWait = awaitBridge(json, dir.resolve(name + "-out-4"));
        decide.set("subject", sourceWait.at("/payload/subject"));
        var answers = decide.putObject("answers");
        if (!approve) answers.put("reason", "隔离原决定");
        if (priced) {
            var priceWait = invoke(coordinator, hashes, signed, run, prefix + "-initial-approval", decide);
            assertThat(priceWait.path("status").textValue()).isEqualTo("WAITING_HUMAN");
            sourceWait = awaitBridge(json, dir.resolve(name + "-out-7"));
            decide.put("approvalId", priceWait.path("approvalId").textValue()).put("decision", "KEEP_DRAFT_PRICE");
            decide.set("subject", sourceWait.at("/payload/subject"));
        }
        var unknown = invoke(coordinator, hashes, signed, run, prefix + "-original", decide);
        assertThat(unknown.path("status").textValue()).isEqualTo("RECOVERY_REQUIRED");
        var pending = store.readPendingReturn(OWNER, 11, 8, run, prefix + "-original").orElseThrow();
        assertThat(pending.origin().rootMessage()).isEqualTo(awaitBridge(json, dir.resolve(name + "-in-4")).path("messageId").textValue());
        assertThat(pending.waitMessage()).isEqualTo(sourceWait.path("messageId").textValue());
        assertThat(store.readPendingReturn(OWNER, 11, 8, run, prefix + "-submit")).isEmpty();
        assertThat(store.readPendingReturn(OWNER, 11, 9, run, prefix + "-original")).isEmpty();
        assertThat(exchanged.get()).isEqualTo(finalCall);
        assertThat(pending.completion() != null).isEqualTo(approve);
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM agent_supervised_draft_exchange WHERE run_id=? AND request_id=?
                """, Integer.class, run, prefix + "-original")).isEqualTo(approve ? 2 : 0);
        assertThat(pending.price() != null).isEqualTo(priced);
        System.out.println(priced ? "HANDOFF_AGENT_EXACT_KEEP_UNKNOWN_RESULT_OK"
                : approve ? "HANDOFF_AGENT_EXACT_APPROVAL_UNKNOWN_RESULT_OK" : "HANDOFF_AGENT_EXACT_RETURN_UNKNOWN_RESULT_OK");
    }

    private static JsonNode awaitBridge(ObjectMapper mapper, Path file) throws Exception {
        return mapper.readTree(awaitFile(file).toFile());
    }

    private static Path awaitFile(Path file) throws Exception {
        for (int attempt = 0; attempt < 350 && !Files.exists(file); attempt++) Thread.sleep(200);
        return file;
    }

    private static void writeBridge(Path file, JsonNode content) throws Exception {
        writeBridge(file, content.toString());
    }

    private static void writeBridge(Path file, String content) throws Exception {
        var temp = Files.createTempFile(file.getParent(), "agent-bridge-", ".tmp");
        Files.writeString(temp, content);
        Files.move(temp, file, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
    }

    private static JsonNode failedResponse(ObjectMapper json, JsonNode outbound) {
        var response = json.createObjectNode().put("schemaVersion", "1.0").put("contractVersion", "1.0")
                .put("kind", "RESULT").put("messageId", "reply-" + outbound.path("messageId").asText())
                .put("workflowId", outbound.path("workflowId").asText()).put("inReplyTo", outbound.path("messageId").asText())
                .put("sentAt", CLOCK.instant().toString()).put("sourceAgent", "marketing-agent").put("targetAgent", "supervisor")
                .put("action", outbound.path("action").asText()).put("status", "FAILED");
        response.putObject("payload").put("code", "DRAFT_LISTING_UNAVAILABLE").put("message", "隔离模拟失败").put("recovery", "NONE");
        return response;
    }

    private static JsonNode invoke(SupervisedDraftCoordinator coordinator, OrchestrationStore hashes,
                                   LocalDraftBoundAuthorization signed, String run, String request, JsonNode input) throws Exception {
        String hash = hashes.hash(hashes.json(Map.of("kind", "supervised-marketing-draft-command-v1", "actor", OWNER,
                "runId", run, "sessionId", "fixture-session", "requestId", request, "command", input)));
        try (var ignored = signed.open(run, request, hash)) {
            return coordinator.command(OWNER, run, "fixture-session", request, input);
        }
    }

    private static Origin readOrigin(JdbcTemplate jdbc, String run, String request) {
        return jdbc.queryForObject("""
                SELECT actor_id,company_id,department_id,permission_revision,credential_epoch,admitted_ms
                FROM agent_supervised_draft_command_origin WHERE run_id=? AND request_id=?
                """, (rows, n) -> new Origin(rows.getString(1), rows.getLong(2), rows.getLong(3),
                rows.getLong(4), rows.getLong(5), rows.getLong(6)), run, request);
    }

    private record Origin(String actor, long company, long department, long permissionRevision, long credentialEpoch,
                          long admittedMs) { }

    @Test
    void exactApprovalUsesOriginalScopeAndNeverReturnsPrivateWorkflowData() throws Exception {
        var db = new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2)
                .addScript("classpath:workflow/supervised-draft-fixture.sql").build();
        try {
            var jdbc = new JdbcTemplate(db);
            var json = new ObjectMapper();
            var store = new SupervisedDraftStore(jdbc, json, new DataSourceTransactionManager(db));
            var run = "fixture-original-approval";
            var key = "fixture-command-" + run;
            var approval = "approval-original";
            long now = CLOCK.millis();
            seed(jdbc, run, OWNER, "marketing.draft.submit-with-images", true, null, 0);
            var state = json.createObjectNode().put("status", "WAITING_HUMAN").put("approval", approval);
            state.putObject("draft").put("body", "private-draft")
                    .putObject("ref").put("contentId", "mwd-original").put("revision", 2).put("contentHash", HASH);
            var receipt = state.deepCopy().put("approvalId", approval).put("runId", run).put("sessionId", "private-session");
            jdbc.update("UPDATE agent_supervised_draft_workflow SET active_request_id=NULL,state_json=?,approval_id=?,approval_expires_ms=? WHERE run_id=?",
                    state.toString(), approval, now + 10000, run);
            jdbc.update("UPDATE agent_supervised_draft_command SET result_json=? WHERE run_id=?", receipt.toString(), run);
            assertThat(store.readHandoffApproval(OWNER, 11, 8, run, key, approval, now)).isEmpty();
            assertThat(store.hasUnverifiedHandoffWorkflow(OWNER, 11, 8, now, 10)).isTrue();
            store.insertCommandOrigin(store.find(OWNER, run, false), key, 11, 8, 1, 0, now - 10);
            var approved = store.readHandoffApproval(OWNER, 11, 8, run, key, approval, now).orElseThrow();
            assertThat(approved.revision()).isEqualTo(2);
            assertThat(store.hasUnverifiedHandoffWorkflow(OWNER, 11, 8, now, 10)).isFalse();
            assertThat(store.hasUnverifiedHandoffWorkflow(OWNER, 11, 9, now, 10)).isTrue();
            assertThat(store.hasUnverifiedHandoffWorkflow(OWNER, 11, 8, now, 0)).isTrue();
            long outgoing = Long.parseLong(OWNER);
            var keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
            var agent = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
            var scope = new MarketingRecoveryInventoryProof.Scope(11, 8, outgoing, outgoing + 1, outgoing + 2,
                    new java.util.UUID(11, outgoing), 1, 1, 2, HASH);
            var request = new MarketingRecoveryInventoryProof.Request(scope, java.util.UUID.randomUUID(),
                    CLOCK.instant().getEpochSecond(), CLOCK.instant().getEpochSecond() + 4);
            var proof = MarketingRecoveryInventoryProof.blockerRequest(request, "marker", keys.getPrivate());
            var source = new MarketingRecoveryInventorySource(jdbc, json, CLOCK, "marker", keys.getPublic(),
                    "agent", agent.getPrivate());
            assertThat(MarketingRecoveryInventoryProof.verifyBlockerResponse(proof, source.observeBlocker(proof),
                    "agent", agent.getPublic(), CLOCK.instant())).isFalse();
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> source.observeBlocker(
                    MarketingRecoveryInventoryProof.request(request, "marker", keys.getPrivate()))).isInstanceOf(AuthzException.class);
            var otherVersion = new MarketingRecoveryInventoryProof.Scope(11, 8, outgoing, outgoing + 1, outgoing + 2,
                    scope.assignment(), 1, 1, 3, HASH);
            var forged = new MarketingRecoveryInventoryProof.RequestProof(new MarketingRecoveryInventoryProof.Request(
                    otherVersion, request.nonce(), request.issuedAt(), request.expiresAt()), proof.keyId(), proof.signature());
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> source.observeBlocker(forged)).isInstanceOf(AuthzException.class);
            assertThat(json.writeValueAsString(approved)).doesNotContain("private-session", "private-draft");
            assertThat(store.readHandoffApproval(OWNER, 11, 9, run, key, approval, now)).isEmpty();
            assertThat(store.readHandoffApproval(OWNER, 11, 8, run, key, "old", now)).isEmpty();
            assertThat(store.readHandoffApproval(OWNER, 11, 8, run, key, approval, now + 10000)).isEmpty();
            jdbc.update("UPDATE agent_supervised_draft_workflow SET lease_token=?,lease_until_ms=? WHERE run_id=?",
                    java.util.UUID.randomUUID().toString(), now + 10, run);
            assertThat(store.readHandoffApproval(OWNER, 11, 8, run, key, approval, now)).isEmpty();
            assertThat(store.hasUnverifiedHandoffWorkflow(OWNER, 11, 8, now, 10)).isTrue();
            ((ObjectNode) receipt.at("/draft/ref")).put("revision", 3);
            jdbc.update("UPDATE agent_supervised_draft_command SET result_json=? WHERE run_id=?", receipt.toString(), run);
            assertThat(store.readHandoffApproval(OWNER, 11, 8, run, key, approval, now + 10)).isEmpty();
            assertThat(store.hasUnverifiedHandoffWorkflow(OWNER, 11, 8, now + 10, 10)).isTrue();
        } finally { db.shutdown(); }
    }

    @Test
    void isolatedAgentVerifiesFinalizeBlockerAcrossProcesses() throws Exception {
        String directory = System.getenv("BK_FINALIZE_BLOCKER_TEST_BRIDGE");
        org.junit.jupiter.api.Assumptions.assumeTrue(directory != null);
        var bridge = Path.of(directory);
        var clock = Clock.systemUTC();
        var db = new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2)
                .addScript("classpath:workflow/supervised-draft-fixture.sql").build();
        try {
            var jdbc = new JdbcTemplate(db);
            var json = new ObjectMapper();
            var keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
            writeBridge(bridge.resolve("agent-public"), com.bkanent.common.security.ServiceIdentityCrypto.encodePublicKey(keys.getPublic()));
            var marketing = com.bkanent.common.security.ServiceIdentityCrypto.decodePublicKey(
                    java.nio.file.Files.readString(awaitFinalize(bridge.resolve("marketing-public"))));
            var source = new MarketingRecoveryInventorySource(jdbc, json, clock, "marketing-finalize", marketing,
                    "agent-finalize", keys.getPrivate());
            for (var scenario : java.util.List.of("clear", "blocked", "old-purpose", "wrong-cut", "expired")) {
                var request = json.readValue(awaitFinalize(bridge.resolve(scenario + ".request")).toFile(),
                        MarketingRecoveryInventoryProof.RequestProof.class);
                if ("blocked".equals(scenario)) {
                    // 加入无原组织的旧工作，验证真实查询不会把它滤掉后当成空。
                    jdbc.update("""
                            INSERT INTO agent_supervised_draft_workflow
                            (run_id,actor_id,session_id,state_json,active_request_id,lease_until_ms,updated_ms)
                            VALUES ('fixture-unclear','41','fixture-private-session','{}','fixture-active',0,?)
                            """, clock.millis());
                }
                if ("clear".equals(scenario) || "blocked".equals(scenario)) {
                    var reply = source.observeBlocker(request);
                    assertThat(reply.blocked()).isEqualTo("blocked".equals(scenario));
                    var encoded = json.writeValueAsString(reply);
                    assertThat(encoded).doesNotContain("fixture-private-session", "fixture-unclear", "fixture-active");
                    writeBridge(bridge.resolve(scenario + ".response"), encoded);
                } else {
                    org.assertj.core.api.Assertions.assertThatThrownBy(() -> source.observeBlocker(request))
                            .isInstanceOf(AuthzException.class);
                    writeBridge(bridge.resolve(scenario + ".response"), "denied");
                }
            }
            assertThat(count(jdbc, "agent_supervised_draft_workflow")).isOne();
            assertThat(count(jdbc, "agent_supervised_draft_command")).isZero();
            System.out.println("HANDOFF_FINALIZE_AGENT_CROSS_PROCESS_SOURCE_OK");
        } finally {
            db.shutdown();
        }
    }

    @Test
    void liveReviewEnumerationUsesIndependentSignedOriginalRows() throws Exception {
        String bridgePath=System.getenv("BK_AGENT_WAITING_ENUM_BRIDGE");
        org.junit.jupiter.api.Assumptions.assumeTrue(bridgePath!=null);
        var bridge=Path.of(bridgePath);
        var data=isolatedMysql(System.getenv("BK_RECOVERY_EVIDENCE_MYSQL_PORT"));
        var jdbc=new JdbcTemplate(data);
        assertThat(jdbc.queryForObject("SELECT nonce FROM bk_recovery_evidence_probe",String.class))
                .isEqualTo(System.getenv("BK_RECOVERY_EVIDENCE_MYSQL_MARKER"));
        var json=new ObjectMapper();
        var stored=new SupervisedDraftStore(jdbc,json,new DataSourceTransactionManager(data));
        var clock=Clock.systemUTC();
        long expires=clock.millis()+600000;
        for (int n=1;n<=3;n++) {
            String run="test-private-waiting-"+n;
            String request="fixture-command-"+run;
            String approval="test-private-approval-"+n;
            seed(jdbc,run,OWNER,n==2?"marketing.draft.submit-with-images":"marketing.draft.submit",true,null,0);
            var state=json.createObjectNode().put("status","WAITING_HUMAN").put("approval",approval).put("expiresMs",expires);
            state.putObject("draft").put("body","sample-private-draft")
                    .putObject("ref").put("contentId","mwd-handoff-"+n).put("revision",n).put("contentHash",HASH);
            var original=state.deepCopy().put("approvalId",approval).put("runId",run).put("sessionId","sample-private-session");
            jdbc.update("UPDATE agent_supervised_draft_workflow SET active_request_id=NULL,state_json=?,approval_id=?,approval_expires_ms=? WHERE run_id=?",
                    state.toString(),approval,expires,run);
            jdbc.update("UPDATE agent_supervised_draft_command SET result_json=? WHERE run_id=?",original.toString(),run);
            if (n!=3) stored.insertCommandOrigin(stored.find(OWNER,run,false),request,11,n==1?8:9,1,0,clock.millis()-10);
        }
        var keys=KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        java.nio.file.Files.writeString(bridge.resolve("wait-agent-pub"),com.bkanent.common.security.ServiceIdentityCrypto.encodePublicKey(keys.getPublic()));
        var marketing=com.bkanent.common.security.ServiceIdentityCrypto.decodePublicKey(java.nio.file.Files.readString(
                awaitFinalize(bridge.resolve("wait-marketing-pub"))));
        var source=new MarketingRecoveryInventorySource(jdbc,json,clock,"wait-marketing",marketing,"wait-agent",keys.getPrivate());
        // 先让仅本测试库的旧缺证件不处在有效期；随后逐项模拟现状态变化，不执行商业命令。
        jdbc.update("UPDATE agent_supervised_draft_workflow SET approval_expires_ms=? WHERE run_id='test-private-waiting-3'",clock.millis()-20);
        for (var phase:List.of("exact","legacy","lease","version","empty")) {
            var request=json.readValue(awaitFinalize(bridge.resolve("review-"+phase+".request")).toFile(),
                    MarketingRecoveryInventoryProof.RequestProof.class);
            if (phase.equals("legacy")) jdbc.update("UPDATE agent_supervised_draft_workflow SET approval_expires_ms=? WHERE run_id='test-private-waiting-3'",expires);
            if (phase.equals("lease")) {
                jdbc.update("UPDATE agent_supervised_draft_workflow SET approval_expires_ms=? WHERE run_id='test-private-waiting-3'",clock.millis()-20);
                jdbc.update("UPDATE agent_supervised_draft_workflow SET lease_token=?,lease_until_ms=? WHERE run_id='test-private-waiting-1'",
                        java.util.UUID.randomUUID().toString(),expires);
            }
            String intake=null;
            if (phase.equals("version")) {
                jdbc.update("UPDATE agent_supervised_draft_workflow SET lease_token=NULL,lease_until_ms=0 WHERE run_id='test-private-waiting-1'");
                intake=jdbc.queryForObject("SELECT state_json FROM agent_supervised_draft_workflow WHERE run_id='test-private-waiting-1'",String.class);
                var altered=(com.fasterxml.jackson.databind.node.ObjectNode)json.readTree(intake);
                ((com.fasterxml.jackson.databind.node.ObjectNode)altered.at("/draft/ref")).put("revision",51);
                jdbc.update("UPDATE agent_supervised_draft_workflow SET state_json=? WHERE run_id='test-private-waiting-1'",altered.toString());
            }
            if (phase.equals("empty")) jdbc.update("UPDATE agent_supervised_draft_workflow SET approval_expires_ms=? WHERE run_id='test-private-waiting-1'",clock.millis()-20);
            var reply=source.observeLiveReviewInventory(request);
            if (intake!=null) jdbc.update("UPDATE agent_supervised_draft_workflow SET state_json=? WHERE run_id='test-private-waiting-1'",intake);
            assertThat(reply.coverage()).isEqualTo(switch(phase){
                case "exact" -> MarketingRecoveryInventoryProof.ReviewCoverage.EXACT_ITEMS;
                case "empty" -> MarketingRecoveryInventoryProof.ReviewCoverage.PROVEN_EMPTY;
                default -> MarketingRecoveryInventoryProof.ReviewCoverage.UNPROVEN;
            });
            var payload=json.writeValueAsString(reply);
            assertThat(payload).doesNotContain("test-private","fixture-command","sample-private","mwd-handoff");
            writeBridge(bridge.resolve("review-"+phase+".response"),json.readTree(payload));
        }
        assertThat(count(jdbc,"agent_supervised_draft_command_origin")).isEqualTo(2);
        assertThat(count(jdbc,"agent_supervised_draft_exchange")).isZero();
        System.out.println("HANDOFF_AGENT_LIVE_REVIEW_NATIVE_SCOPE_AND_PRIVACY_OK");
    }

    private static Path awaitFinalize(Path path) throws Exception {
        for (int n = 0; n < 3600 && !java.nio.file.Files.exists(path); ++n) Thread.sleep(100);
        if (!java.nio.file.Files.exists(path)) throw new IllegalStateException("隔离办结探针未收到信封");
        return path;
    }

    private static void seed(JdbcTemplate jdbc, String run, String owner, String operation, boolean finished,
                             String lease, long until) {
        String request = "fixture-command-" + run;
        // 不放原稿、私人会话或授权凭证；索引也不会反序列化此字段。
        jdbc.update("""
                INSERT INTO agent_supervised_draft_workflow
                    (run_id,actor_id,session_id,state_json,active_request_id,lease_token,lease_until_ms,updated_ms)
                VALUES (?,?,'fixture-session','{}',?,?,?,?)
                """, run, owner, request, lease, until, CLOCK.millis());
        jdbc.update("""
                INSERT INTO agent_supervised_draft_command(run_id,request_id,input_hash,required_operation,result_json)
                VALUES (?,?,?,?,?)
                """, run, request, HASH, operation, finished ? "{}" : null);
    }

    private static LocalDraftBoundAuthorization sign(KeyPair key, String actor, long company, long department,
                                                     String... permissions) {
        return new LocalDraftBoundAuthorization(key, actor, "fixture-session", List.of(permissions),
                Map.of(AuthzContract.COMPANY_IDENTITY, company, AuthzContract.DEPARTMENT_IDENTITY, department));
    }

    private static List<String> ids(List<JsonNode> rows) { return rows.stream().map(row -> row.path("runId").asText()).toList(); }

    private static int count(JdbcTemplate jdbc, String table) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
    }

    private static DataSource isolatedMysql(String port) {
        int localPort = Integer.parseInt(port);
        assertThat(localPort).isBetween(1025, 65535);
        var data = new com.mysql.cj.jdbc.MysqlDataSource();
        data.setUrl("jdbc:mysql://127.0.0.1:" + localPort + "/bk_agent"
                + "?sslMode=DISABLED&allowPublicKeyRetrieval=true&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true");
        data.setUser("bk_recovery_evidence_probe");
        data.setPassword(System.getenv("BK_RECOVERY_EVIDENCE_MYSQL_SECRET"));
        return data;
    }

    private record TransactionTemplateForFixture(DataSource data) {
        void finish(JdbcTemplate jdbc) {
            var tx = new org.springframework.transaction.support.TransactionTemplate(new DataSourceTransactionManager(data));
            tx.executeWithoutResult(ignored -> {
                jdbc.update("UPDATE agent_supervised_draft_workflow SET active_request_id=NULL WHERE run_id='fixture-owner-released'");
                jdbc.update("UPDATE agent_supervised_draft_command SET result_json='{}' WHERE run_id='fixture-owner-released'");
            });
        }
    }
}
