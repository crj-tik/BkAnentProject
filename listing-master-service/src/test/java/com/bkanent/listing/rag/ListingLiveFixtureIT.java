package com.bkanent.listing.rag;

import com.bkanent.common.rag.*;
import com.bkanent.common.rpc.RagRetrievalRpcService;
import com.bkanent.listing.config.ListingRagProperties;
import com.bkanent.listing.converter.ListingConverter;
import com.bkanent.listing.entity.ListingEntity;
import com.bkanent.listing.mapper.ListingMapper;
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
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 仅用固定合成源和本进程 H2，不接收题目、预期答案、连接地址或服务凭据。 */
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

    record Row(long id, int revision, RagIndexOperation operation, Map<String, String> fields) { }
    record Proof(long id, long revision, String status, String operation, String documentId, String hash,
                 String eventId, String databaseHash) { }

    @Test void localProjectionAndReadback() throws Exception {
        var dir = Path.of(System.getProperty("rag.live.listing"));
        var source = Files.readAllBytes(dir.resolve("source.json"));
        assertEquals(SOURCE, HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(source)));
        var rows = JSON.readValue(source, Row[].class);
        assertEquals(140, rows.length);
        schema();
        var proofs = new ArrayList<Proof>();
        var ids = new LinkedHashSet<Long>();
        var commands = new ArrayList<RagIndexEvent>();
        new TransactionTemplate(new DataSourceTransactionManager(db)).executeWithoutResult(tx -> {
            for (Row row : rows) {
                ids.add(row.id());
                var typed = entity(row);
                var persisted = roundTrip(row.id(), typed);
                // 两条独立的 Outbox 历史，源字段与业务存取结果分别核对，不能复用一条记录的摘要。
                var direct = publish("source_view", row, typed);
                var stored = publish("public", row, persisted);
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
                commands.add(direct);
                proofs.add(new Proof(row.id(), direct.revision(), typed == null ? null : typed.getStatus(),
                        row.operation().name(), direct.documentId(), direct.contentHash(), direct.eventId(), stored.contentHash()));
            }
            assertEquals(120, ids.size());
            assertEquals(110, jdbc.queryForObject("SELECT COUNT(*) FROM listing_info WHERE deleted=0", Integer.class));
            assertEquals(10, jdbc.queryForObject("SELECT COUNT(*) FROM listing_rag_revision WHERE tombstone", Integer.class));
            assertEquals(140, jdbc.queryForObject("SELECT COUNT(*) FROM listing_rag_outbox", Integer.class));
            readback(ids);
        });
        Files.write(dir.resolve("events.json"), JSON.writeValueAsBytes(commands), StandardOpenOption.CREATE_NEW);
        Files.write(dir.resolve("proofs.json"), JSON.writeValueAsBytes(proofs), StandardOpenOption.CREATE_NEW);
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
        String listing = Files.readString(SQL.resolve("20261012_listing_rag.sql"));
        for (String name : List.of("listing_rag_revision", "listing_rag_outbox")) {
            int start = listing.indexOf("CREATE TABLE IF NOT EXISTS " + name + " (");
            String table = listing.substring(start, listing.indexOf(") ENGINE=", start)) + ")";
            jdbc.execute(table);
            jdbc.execute(table.replace("EXISTS " + name, "EXISTS source_view." + name));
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
        outbox.lock(row.id());
        var event = outbox.publishLocked(row.id(), item);
        assertEquals(row.revision(), event.revision());
        assertEquals(row.operation(), event.operation());
        assertEquals(RagDocumentIds.listing(row.id()), event.documentId());
        var revision = outbox.revision(row.id());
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
            assertEquals(ids, new HashSet<>(keys));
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
        assertEquals(80, result.retrieval().candidates().size());
        verify(mapper).selectProspectReadback(anyCollection());
    }
}
