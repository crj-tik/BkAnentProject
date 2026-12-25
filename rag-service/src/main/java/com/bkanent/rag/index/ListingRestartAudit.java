package com.bkanent.rag.index;

import com.bkanent.common.rag.*;
import com.bkanent.rag.security.http.RagHttpDeadline;
import com.bkanent.rag.storage.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.*;
import java.util.function.Consumer;
import javax.sql.DataSource;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;

/** 独占实例启动前的只读核对。按主键分页，跨后端查询不长期占用数据库连接或行锁。 */
public final class ListingRestartAudit {
    private static final int PAGE_SIZE = 32;
    private static final String PAGE = """
            SELECT d.*,e.event_id,e.space_id AS event_space,e.document_id AS event_document,e.revision,
                   e.content_hash,e.payload_hash,e.schema_version AS event_schema,e.operation,e.canonical_payload,
                   e.state AS event_state,e.error_code
            FROM rag_document_state d LEFT JOIN rag_index_event e ON e.event_id=d.latest_event_id
            WHERE d.space_id=?
            """;
    private static final String INVALID_EVENTS = """
            SELECT 1 FROM rag_index_event e LEFT JOIN rag_document_state d
              ON d.space_id=e.space_id AND d.document_id=e.document_id
            WHERE d.document_id IS NULL OR e.revision<1 OR e.revision>d.latest_revision
               OR e.state NOT IN ('APPLIED','STALE','CONFLICT')
               OR (e.state='STALE' AND e.revision>=d.latest_revision)
               OR (e.state='APPLIED' AND (e.revision<>d.latest_revision OR e.content_hash<>d.latest_hash
                   OR e.payload_hash<>d.latest_payload_hash OR e.schema_version<>d.schema_version
                   OR e.operation<>CASE WHEN d.tombstone THEN 'DELETE' ELSE 'UPSERT' END OR e.error_code IS NOT NULL))
            LIMIT 1
            """;
    private final JdbcTemplate jdbc;
    private final IndexPayloadCodec codec = new IndexPayloadCodec();
    private final RagSpaceDefinition space;
    private final String binding;

    public ListingRestartAudit(DataSource dataSource, RagSpaceDefinition space, String binding) {
        this.jdbc = new JdbcTemplate(dataSource);
        jdbc.setQueryTimeout(5);
        this.space = space;
        this.binding = binding;
    }

    public void verify(ElasticsearchProjectionStore keyword, SpringAiMilvusDocumentStore vector) {
        // 先核实所有账本归属再访问后端。结束时重读水位，防止核对期间发生换版。
        long deadline = RagHttpDeadline.capture(Duration.ofMinutes(2));
        try (var ignored = RagHttpDeadline.until(deadline, () -> RagHttpDeadline.remainingNanos(deadline))) {
            var before = scan(page -> { });
            keyword.inspectSchema(space);
            vector.verifySchema(space);
            counts(before.live(), keyword, vector);
            var checked = scan(page -> {
                keyword.verifyListingPage(space, page);
                vector.verifyListingPage(space, page);
            });
            counts(before.live(), keyword, vector);
            if (!before.equals(checked) || !before.equals(scan(page -> { }))) throw blocked("listingChanged");
            RagHttpDeadline.remainingNanos(deadline);
            LoggerFactory.getLogger(ListingRestartAudit.class).info(
                    "listing-resume binding={} watermark={} live={} deleted={} events={}",
                    binding, before.digest(), before.live(), before.deleted(), before.events());
        } catch (RagException failure) {
            throw failure;
        } catch (RuntimeException invalid) {
            // 禁止向启动日志透传 SQL、事件载荷和后端明细。
            throw blocked("listingAudit");
        }
    }

    private void counts(long live, ElasticsearchProjectionStore keyword, SpringAiMilvusDocumentStore vector) {
        if (keyword.listingCount(space) != live) throw blocked("listingKeywordCount");
        if (vector.listingCount(space) != live) throw blocked("listingVectorCount");
    }

    private Watermark scan(Consumer<Map<String, ListingProjection>> verifyPage) {
        RagHttpDeadline.checkDispatch();
        long events = jdbc.queryForObject("SELECT COUNT(*) FROM rag_index_event", Long.class);
        if (events == 0 || !jdbc.queryForList(INVALID_EVENTS).isEmpty()) throw blocked("listingEvents");
        var digest = sha256();
        long live = 0;
        long deleted = 0;
        String last = null;
        while (true) {
            RagHttpDeadline.checkDispatch();
            // 沿 (space_id, document_id) 主键续页，另以全表总数拒绝混入的其他空间。
            String sql = PAGE + (last == null ? "" : " AND d.document_id>?") + " ORDER BY d.document_id LIMIT ?";
            var rows = jdbc.query(sql, (rs, n) -> projection(rs),
                    last == null ? new Object[]{space.spaceId(), PAGE_SIZE} : new Object[]{space.spaceId(), last, PAGE_SIZE});
            if (rows.isEmpty()) break;
            var page = new LinkedHashMap<String, ListingProjection>();
            for (var row : rows) {
                last = row.document().documentId();
                if (page.put(last, row) != null) throw blocked("listingDocuments");
                if (row.deleted()) deleted++; else live++;
                digest.update(row.document().canonicalPayload().getBytes(StandardCharsets.UTF_8));
                digest.update((byte) 0);
                if (!row.deleted()) digest.update(row.vectorDigest().getBytes(StandardCharsets.US_ASCII));
            }
            verifyPage.accept(Collections.unmodifiableMap(page));
        }
        if (live + deleted == 0 || live + deleted != jdbc.queryForObject("SELECT COUNT(*) FROM rag_document_state", Long.class)) {
            throw blocked("listingDocuments");
        }
        return new Watermark(live, deleted, events, HexFormat.of().formatHex(digest.digest()));
    }

    private ListingProjection projection(ResultSet rs) throws SQLException {
        if (!binding.equals(rs.getString("listing_binding_sha256")) || !space.spaceId().equals(rs.getString("space_id"))
                || !space.schemaVersion().equals(rs.getString("schema_version"))) throw blocked("listingBinding");
        long version = rs.getLong("latest_revision");
        if (version <= 0 || !"APPLIED".equals(rs.getString("state")) || !"APPLIED".equals(rs.getString("event_state"))
                || version != rs.getLong("keyword_applied_revision") || version != rs.getLong("vector_applied_revision")
                || rs.getString("keyword_error") != null || rs.getString("vector_error") != null || rs.getString("error_code") != null
                || rs.getTimestamp("keyword_next_retry_at") != null || rs.getTimestamp("vector_next_retry_at") != null) {
            throw blocked("listingWatermark");
        }
        String payload = rs.getString("canonical_payload");
        RagIndexEvent event = codec.decode(payload);
        String identity = RagCanonicalHash.eventPayloadHash(event);
        boolean deleted = event.operation() == RagIndexOperation.DELETE;
        String vector = rs.getString("listing_vector_sha256");
        if (!codec.encode(event).equals(payload)
                || !event.spaceId().equals(space.spaceId()) || !event.spaceId().equals(rs.getString("event_space"))
                || !event.documentId().equals(rs.getString("document_id")) || !event.documentId().equals(rs.getString("event_document"))
                || !event.eventId().equals(rs.getString("latest_event_id")) || !event.eventId().equals(rs.getString("event_id"))
                || !event.schemaVersion().equals(space.schemaVersion()) || !event.schemaVersion().equals(rs.getString("event_schema"))
                || event.revision() != version || version != rs.getLong("revision")
                || !event.operation().name().equals(rs.getString("operation")) || deleted != rs.getBoolean("tombstone")
                || !event.contentHash().equals(rs.getString("latest_hash")) || !event.contentHash().equals(rs.getString("content_hash"))
                || !identity.equals(rs.getString("latest_payload_hash")) || !identity.equals(rs.getString("payload_hash"))
                || (deleted ? vector != null : vector == null || !vector.matches("[0-9a-f]{64}"))) {
            throw blocked("listingEvent");
        }
        return new ListingProjection(new IndexDocument(event, payload), vector);
    }

    private record Watermark(long live, long deleted, long events, String digest) { }

    private static MessageDigest sha256() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    private static RagException blocked(String field) {
        return new RagException(RagErrorCode.SPACE_NOT_READY, field);
    }
}
