package com.bkanent.listing.rag;

import com.bkanent.common.rag.*;
import com.bkanent.common.rpc.RagRetrievalRpcService;
import com.bkanent.listing.config.ListingRagProperties;
import com.bkanent.listing.converter.ListingConverter;
import com.bkanent.listing.entity.ListingEntity;
import com.bkanent.listing.mapper.ListingMapper;
import com.bkanent.listing.rpc.RagFilteredListingRpcServiceImpl;
import com.bkanent.listing.search.ListingKnowledgeDocumentAssembler;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.jdbc.core.BeanPropertyRowMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.nio.file.*;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 使用本进程 H2。建库和发布仅用合成源，回查再单独读取请求，两个阶段都无答案或外部凭据。 */
class ListingLiveFixtureIT {
    private static final String SOURCE = "c22fe38f0fcd7a75428cf33854e504fb45d226f454294ec8f9f0561c24677ebc";
    private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules();
    private static final Path SQL = Path.of("../sql/migrations");
    private final DriverManagerDataSource db = new DriverManagerDataSource(
            "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
    private final JdbcTemplate jdbc = new JdbcTemplate(db);
    private final ListingMapper mapper = mock(ListingMapper.class);
    private final ListingRagOutbox outbox = new ListingRagOutbox(jdbc, mapper, JSON, new ListingConverter(),
            new ListingKnowledgeDocumentAssembler(), new ListingRagProperties());
    private final ListingRagOutbox control = new ListingRagOutbox(jdbc, mapper, JSON, new ListingConverter(),
            new ListingKnowledgeDocumentAssembler(), new ListingRagProperties());

    record Row(long id, int revision, RagIndexOperation operation, Map<String, String> fields) { }
    record Proof(long id, long revision, String status, String operation, String documentId, String hash,
                 String eventId, String databaseHash, String unboundHash) { }

    @Test void onlyTheCandidateBindsThePinnedSource() {
        var file = Path.of(System.getProperty("rag.live.listing"), "source.json");
        for (var profile : List.of("distributed", "t05-live-candidate", "local")) {
            try (var context = new org.springframework.context.annotation.AnnotationConfigApplicationContext()) {
                var env = context.getEnvironment();
                env.setActiveProfiles("distributed", profile);
                if (profile.equals("local")) env.addActiveProfile("t05-live-candidate");
                env.getPropertySources().addFirst(new org.springframework.core.env.MapPropertySource(
                        "test", Map.of("T05_LISTING_SOURCE", file.toString())));
                context.register(ListingProjectionSource.class);
                context.registerBean(ListingRagOutbox.class, () -> new ListingRagOutbox(jdbc, mapper, JSON,
                        new ListingConverter(), new ListingKnowledgeDocumentAssembler(), new ListingRagProperties()));
                context.refresh();
                var writer = context.getBean(ListingRagOutbox.class);
                var revision = new ListingRagOutbox.Revision(1, false, "unknown", "event");
                if (profile.equals("t05-live-candidate")) {
                    assertThrows(RagException.class, () -> writer.verifiedSource(1L, revision, null));
                } else {
                    assertTrue(writer.verifiedSource(1L, revision, null).isEmpty());
                }
            }
        }
    }

    @Test void localProjectionAndReadback() throws Exception {
        var dir = Path.of(System.getProperty("rag.live.listing"));
        var source = Files.readAllBytes(dir.resolve("source.json"));
        assertEquals(SOURCE, HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(source)));
        var rows = JSON.readValue(source, Row[].class);
        assertEquals(140, rows.length);
        var binding = new ListingProjectionSource(dir.resolve("source.json").toString());
        var bytes = Files.readAllBytes(dir.resolveSibling("entry").resolve("requests.json"));
        assertEquals("6feaf2820775e9451c2badc33226e04ecb45d34a9d90f56f2eb0394bdc56049c",
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
        var requests = JSON.readValue(bytes, RagSearchRequest[].class);
        outbox.useSource(binding);
        schema();
        var proofs = new ArrayList<Proof>();
        var ids = new LinkedHashSet<Long>();
        var commands = new ArrayList<RagIndexEvent>();
        new TransactionTemplate(new DataSourceTransactionManager(db)).executeWithoutResult(tx -> {
            for (Row row : rows) {
                ids.add(row.id());
                var typed = entity(row);
                var persisted = roundTrip(row.id(), typed);
                // 三套独立出站历史。只有重新读取并核对业务表后发布的事件可以交给后续检验。
                var direct = publish("source_view", row, typed);
                var stored = publish("unbound_view", row, persisted);
                var verified = publish("public", row, persisted);
                assertEquals(direct.document(), verified.document());
                assertEquals(direct.contentHash(), verified.contentHash());
                assertNotEquals(direct.eventId(), verified.eventId());
                assertEquals(direct.documentId(), stored.documentId());
                assertEquals(direct.revision(), stored.revision());
                if (typed != null) {
                    assertEquals(0, typed.getArea().compareTo(persisted.getArea()));
                    assertEquals(0, typed.getTotalPrice().compareTo(persisted.getTotalPrice()));
                    assertEquals(2, persisted.getArea().scale());
                    assertEquals(6, persisted.getTotalPrice().scale());
                    assertNull(typed.getOcrStatus());
                    assertEquals("PENDING", persisted.getOcrStatus());
                    assertNotEquals(direct.document().content(), stored.document().content());
                    assertNotEquals(direct.contentHash(), stored.contentHash());
                    assertFalse(direct.document().attributes().containsKey("ocrStatus"));
                    assertEquals(RagValue.string("PENDING"), stored.document().attributes().get("ocrStatus"));
                } else {
                    assertEquals(direct.contentHash(), stored.contentHash());
                }
                commands.add(verified);
                proofs.add(new Proof(row.id(), direct.revision(), typed == null ? null : typed.getStatus(),
                        row.operation().name(), direct.documentId(), direct.contentHash(), verified.eventId(),
                        verified.contentHash(), stored.contentHash()));
            }
            assertEquals(120, ids.size());
            assertEquals(110, jdbc.queryForObject("SELECT COUNT(*) FROM listing_info WHERE deleted=0", Integer.class));
            assertEquals(10, jdbc.queryForObject("SELECT COUNT(*) FROM listing_rag_revision WHERE tombstone", Integer.class));
            assertEquals(140, jdbc.queryForObject("SELECT COUNT(*) FROM listing_rag_outbox", Integer.class));
            readback(ids);
            filteredReadback(requests, ids.iterator().next());
        });
        Files.write(dir.resolve("events.json"), JSON.writeValueAsBytes(commands), StandardOpenOption.CREATE_NEW);
        Files.write(dir.resolve("proofs.json"), JSON.writeValueAsBytes(proofs), StandardOpenOption.CREATE_NEW);
    }

    @Test void rejectsSourceDriftAndLeavesTheRowUntouched(@org.junit.jupiter.api.io.TempDir Path tmp) throws Exception {
        var file = Path.of(System.getProperty("rag.live.listing"), "source.json");
        var changed = Files.writeString(tmp.resolve("changed.json"), Files.readString(file) + " ");
        assertThrows(RagException.class, () -> new ListingProjectionSource(changed.toString()));
        var source = new ListingProjectionSource(file.toString());
        var row = JSON.readValue(file.toFile(), Row[].class)[0];
        schema();
        var id = row.id();
        var stored = roundTrip(id, entity(row));
        var projected = source.restore(id, row.revision(), stored);
        assertNotSame(stored, projected);
        assertEquals("PENDING", stored.getOcrStatus());
        assertEquals(2, stored.getArea().scale());
        assertThrows(RagException.class, () -> source.restore(id, 99, stored));
        assertThrows(RagException.class, () -> source.restore(id, row.revision(), null));
        assertThrows(RagException.class, () -> source.restore(id + 1, row.revision(), stored));
        when(mapper.selectById(id)).thenReturn(stored);
        outbox.useSource(source);
        var event = outbox.publishCurrent(id);
        assertEquals(event, JSON.readValue(jdbc.queryForObject(
                "SELECT payload FROM listing_rag_outbox WHERE listing_id=?", String.class, id), RagIndexEvent.class));
        var wrong = new ListingRagOutbox.Revision(event.revision(), false, "different", event.eventId());
        assertThrows(RagException.class, () -> outbox.verifiedSource(id, wrong, stored));
        for (var change : List.<java.util.function.Consumer<ListingEntity>>of(
                e -> e.setArea(new BigDecimal("70.0001")), e -> e.setTotalPrice(BigDecimal.ONE),
                e -> e.setStatus("OFF_SALE"), e -> e.setDeleted(1), e -> e.setOcrStatus("DONE"),
                e -> e.setTitle(null), e -> e.setDescription("新增字段"), e -> e.setImageUrls("[]"))) {
            var altered = roundTrip(id, entity(row));
            change.accept(altered);
            var failure = assertThrows(RagException.class, () -> source.restore(id, row.revision(), altered));
            assertEquals(RagErrorCode.INDEX_CONFLICT, failure.code());
        }
        assertThrows(RagException.class, () -> outbox.publishCurrent(id));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM listing_rag_outbox", Integer.class));
        assertEquals(event.eventId(), outbox.revision(id).eventId());
    }

    private ListingEntity entity(Row row) {
        if (row.operation() == RagIndexOperation.DELETE) {
            assertTrue(row.fields().isEmpty());
            return null;
        }
        assertEquals(RagIndexOperation.UPSERT, row.operation());
        var fields = row.fields();
        var item = new ListingEntity();
        item.setId(row.id());
        item.setTitle(fields.get("title"));
        item.setAddress(fields.get("address"));
        item.setLayout(fields.get("layout"));
        item.setArea(new BigDecimal(fields.get("area")));
        item.setTotalPrice(new BigDecimal(fields.get("totalPrice")));
        item.setStatus(fields.get("status"));
        item.setFloorLevel(fields.get("floorLevel"));
        item.setDecoration(fields.get("decoration"));
        item.setSchoolZone(fields.get("schoolZone"));
        item.setTraffic(fields.get("traffic"));
        item.setDescription(fields.get("description"));
        item.setVerificationStatus(fields.get("verificationStatus"));
        return item;
    }

    private void schema() throws Exception {
        // 仅提取受管清单中与本试验相关的表定义。绝不对外部数据源执行迁移。
        String bootstrap = Files.readString(SQL.resolve("20261013_mysql_init_bootstrap.sql"));
        String ddl = bootstrap.substring(bootstrap.indexOf("CREATE TABLE IF NOT EXISTS listing_info ("));
        jdbc.execute(ddl.substring(0, ddl.indexOf(") ENGINE=")) + ")");
        String corrections = Files.readString(SQL.resolve("20261202_listing_correction.sql"));
        for (String action : List.of("MODIFY COLUMN total_price", "ADD COLUMN description")) {
            int start = corrections.indexOf("ALTER TABLE listing_info " + action);
            jdbc.execute(corrections.substring(start, corrections.indexOf("'", start)));
        }
        jdbc.execute("CREATE SCHEMA source_view");
        jdbc.execute("CREATE SCHEMA unbound_view");
        String listing = Files.readString(SQL.resolve("20261012_listing_rag.sql"));
        for (String name : List.of("listing_rag_revision", "listing_rag_outbox")) {
            int start = listing.indexOf("CREATE TABLE IF NOT EXISTS " + name + " (");
            String table = listing.substring(start, listing.indexOf(") ENGINE=", start)) + ")";
            jdbc.execute(table);
            jdbc.execute(table.replace("EXISTS " + name, "EXISTS source_view." + name));
            jdbc.execute(table.replace("EXISTS " + name, "EXISTS unbound_view." + name));
        }
    }

    private ListingEntity roundTrip(long id, ListingEntity item) {
        if (item == null) {
            assertEquals(1, jdbc.update("UPDATE listing_info SET deleted=1 WHERE id=? AND deleted=0", id));
            return null;
        }
        jdbc.update("""
                MERGE INTO listing_info(id,title,address,layout,area,total_price,status,floor_level,decoration,
                school_zone,traffic,description,verification_status) KEY(id) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)
                """, id, item.getTitle(), item.getAddress(), item.getLayout(), item.getArea(), item.getTotalPrice(),
                item.getStatus(), item.getFloorLevel(), item.getDecoration(), item.getSchoolZone(), item.getTraffic(),
                item.getDescription(), item.getVerificationStatus());
        return jdbc.queryForObject("SELECT * FROM listing_info WHERE id=? AND deleted=0",
                BeanPropertyRowMapper.newInstance(ListingEntity.class), id);
    }

    private RagIndexEvent publish(String schema, Row row, ListingEntity item) {
        jdbc.execute("SET SCHEMA " + schema);
        var writer = schema.equals("public") ? outbox : control;
        writer.lock(row.id());
        var event = writer.publishLocked(row.id(), item);
        assertEquals(row.revision(), event.revision());
        assertEquals(row.operation(), event.operation());
        assertEquals(RagDocumentIds.listing(row.id()), event.documentId());
        var revision = writer.revision(row.id());
        assertEquals(event.contentHash(), revision.hash());
        assertEquals(event.eventId(), revision.eventId());
        assertEquals(event.revision(), revision.revision());
        assertEquals(item == null, revision.tombstone());
        return event;
    }

    private void readback(Set<Long> ids) {
        // 只做领域防线试验。模拟各编号的首版提示，真实 SQL 读取 H2，身份和召回是替身。
        var identity = mock(ListingRagIdentity.class);
        when(identity.requireReader(any())).thenReturn(new AuthRagPrincipal(7L, "BROKER", true, true, Long.MAX_VALUE));
        when(mapper.selectProspectReadback(anyCollection())).thenAnswer(call -> {
            Collection<Long> keys = call.getArgument(0);
            return jdbc.query("SELECT * FROM listing_info WHERE deleted=0 AND status='ON_SALE' AND id IN ("
                    + String.join(",", Collections.nCopies(keys.size(), "?")) + ")",
                    BeanPropertyRowMapper.newInstance(ListingEntity.class), keys.toArray());
        });
        RagRetrievalRpcService retrieval = (r, a, c, s) -> {
            assertTrue(r.filters().isEmpty());
            return ListingRagFacadeTest.response(r, ids.stream().map(ListingRagFacadeTest::candidate).toList());
        };
        var factory = new StaticListableBeanFactory();
        factory.addBean("rpc", retrieval);
        var facade = new ListingRagFacade(identity, mock(ListingRagGrantService.class),
                factory.getBeanProvider(RagRetrievalRpcService.class), mapper, new ListingConverter(),
                new ListingKnowledgeDocumentAssembler(), outbox);
        var result = facade.search(ListingRagFacadeTest.input(100, 100, 150), new RagCredentialContext("fixture"), "7");
        var survivors = result.matches().stream().map(m -> m.listing().id()).toList();
        assertEquals(80, survivors.size());
        assertEquals(ids.stream().filter(id -> id % 10 < 4).toList(), survivors);
        assertFalse(result.context().contains("STALE PRIVATE CONTENT"));
        assertTrue(result.context().contains("面积: 70；总价: 350.0000；"));
        assertEquals(80, result.retrieval().candidates().size());
        verify(mapper).selectProspectReadback(ids);
    }

    private void filteredReadback(RagSearchRequest[] requests, long unrelated) {
        assertEquals(20, requests.length);
        var properties = new ListingRagProperties();
        properties.setSecret(UUID.randomUUID().toString());
        var caller = new ListingRagProperties.TrustedCaller();
        caller.setCallerService("agent-service");
        caller.setSecret(UUID.randomUUID().toString());
        properties.getTrustedCallers().put("entry", caller);
        var identity = spy(new ListingRagIdentity(properties, null));
        var token = new RagCredentialContext(UUID.randomUUID().toString());
        doReturn(new AuthRagPrincipal(7L, "BROKER", true, true, Long.MAX_VALUE)).when(identity).requireReader(token);
        var seen = new HashSet<Long>();
        RagRetrievalRpcService retrieval = (request, auth, credentials, scope) -> {
            long id = RagListingIdFilter.require(request);
            assertTrue(seen.add(id));
            assertNotEquals(unrelated, id);
            // 故意送入指定对象首版及一条可读的旁路提示，均不能作为最终答案。
            return ListingRagFacadeTest.response(request, List.of(
                    ListingRagFacadeTest.candidate(id), ListingRagFacadeTest.candidate(unrelated)));
        };
        var factory = new StaticListableBeanFactory();
        factory.addBean("rpc", retrieval);
        var facade = new ListingRagFacade(identity, mock(ListingRagGrantService.class),
                factory.getBeanProvider(RagRetrievalRpcService.class), mapper, new ListingConverter(),
                new ListingKnowledgeDocumentAssembler(), outbox);
        var entry = new RagFilteredListingRpcServiceImpl(identity, facade);
        for (var request : requests) {
            long now = Instant.now().getEpochSecond();
            var signature = RagRequestSigner.sign(new RagAuthEnvelope(1, "entry", ListingRagIdentity.SERVICE,
                    "agent-service", RagOperation.SEARCH, request.requestId(), RagCanonicalHash.requestHash(request),
                    RagActorMode.USER, "7", now, now + 60, RagCanonicalHash.credentialDigest(token), null),
                    ListingRagIdentity.bytes(caller.getSecret()));
            var result = entry.search(request, signature, token);
            verify(mapper).selectProspectReadback(Set.of(RagListingIdFilter.require(request)));
            assertTrue(result.matches().isEmpty());
            assertTrue(result.retrieval().candidates().isEmpty());
            assertEquals("", result.context());
        }
        assertEquals(20, seen.size());
        verify(identity, times(40)).requireReader(token);
    }
}
