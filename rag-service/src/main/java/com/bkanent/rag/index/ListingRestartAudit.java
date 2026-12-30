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

/** 独占实例的只读核对。全量扫描按主键分页，授权重放时单独锁定目标文档。 */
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
            WHERE e.space_id=? AND (d.document_id IS NULL OR e.revision<1 OR e.revision>d.latest_revision
               OR e.state NOT IN ('APPLIED','STALE','CONFLICT','ACCEPTED','APPLYING','RETRY_PENDING')
               OR (e.state='STALE' AND e.revision>=d.latest_revision)
               OR (e.state NOT IN ('STALE','CONFLICT') AND (e.revision<>d.latest_revision OR e.content_hash<>d.latest_hash
                   OR e.payload_hash<>d.latest_payload_hash OR e.schema_version<>d.schema_version
                   OR e.operation<>CASE WHEN d.tombstone THEN 'DELETE' ELSE 'UPSERT' END
                   OR (e.state<>d.state AND NOT (d.state='APPLYING' AND e.state IN ('ACCEPTED','RETRY_PENDING')))
                   OR (e.state='APPLIED' AND e.error_code IS NOT NULL))))
            LIMIT 1
            """;
    private final JdbcTemplate jdbc;
    private final IndexPayloadCodec codec = new IndexPayloadCodec();
    private final RagSpaceDefinition space;
    private final String binding;
    private final Set<String> registered;

    public ListingRestartAudit(DataSource dataSource, RagSpaceDefinition space, String binding, Set<String> registered) {
        this.registered = Set.copyOf(registered);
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
                    "listing-resume binding={} watermark={} live={} deleted={} events={} space={}",
                    binding, before.digest(), before.live(), before.deleted(), before.events(), space.spaceId());
        } catch (RagException failure) {
            throw failure;
        } catch (RuntimeException invalid) {
            // 禁止向启动日志透传 SQL、事件载荷和后端明细。
            throw blocked("listingAudit");
        }
    }

    /** 只读联调须命中重启前独立封存的全库行摘要及旧向量摘要，不向恢复队列交付票据。 */
    public void verifySnapshot(String expected, ElasticsearchProjectionStore keyword, SpringAiMilvusDocumentStore vector) {
        long deadline = RagHttpDeadline.capture(Duration.ofMinutes(2));
        try (var ignored = RagHttpDeadline.until(deadline, () -> RagHttpDeadline.remainingNanos(deadline))) {
            if (!"listing.knowledge".equals(space.spaceId()) || !registered.equals(Set.of(space.spaceId()))
                    || !"bk_rag_t05_qwen".equals(jdbc.queryForObject("SELECT DATABASE()", String.class))) {
                throw blocked("snapshotDatabase");
            }
            String before = rowSeal();
            Integer shape = jdbc.queryForObject("""
                    SELECT COUNT(*) FROM rag_document_state WHERE
                    (state='ACCEPTED' AND latest_revision=2 AND keyword_applied_revision=1 AND vector_applied_revision=1)
                    OR (state='RETRY_PENDING' AND latest_revision=2 AND keyword_applied_revision=2 AND vector_applied_revision=0)
                    OR state='APPLIED'
                    """, Integer.class);
            if (!Integer.valueOf(120).equals(shape)) throw blocked("snapshotShape");
            keyword.inspectSchema(space);
            vector.verifySchema(space);
            var tickets = recoveryPlan(keyword, vector);
            if (tickets.size() != 10) throw blocked("snapshotSize");
            var old = new TreeMap<String,String>();
            int stale = 0;
            for (var entry : tickets.entrySet()) {
                var ticket = entry.getValue();
                var stored = ticket.vector().orElseThrow();
                if (stored.revision() != 1 || stored.vectorDigest() == null
                        || !stored.vectorDigest().matches("[0-9a-f]{64}")) throw blocked("snapshotVector");
                if (ticket.keyword().isPresent()) {
                    var text = ticket.keyword().get();
                    if (text.revision() != 1 || !stored.contentHash().equals(text.contentHash())) throw blocked("snapshotOld");
                    stale++;
                }
                String doc = jdbc.queryForObject("SELECT document_id FROM rag_document_state WHERE latest_event_id=?",
                        String.class, entry.getKey());
                if (old.put(doc, stored.vectorDigest()) != null) throw blocked("snapshotDuplicate");
            }
            if (stale != 5 || !before.equals(rowSeal()) || !snapshotHash(before, old).equals(expected)) {
                throw blocked("snapshotChanged");
            }
            RagHttpDeadline.remainingNanos(deadline);
            LoggerFactory.getLogger(ListingRestartAudit.class).info("T05_SNAPSHOT_VERIFIED seal={} pending={}", expected, tickets.size());
        } catch (RagException failure) { throw failure; }
        catch (Exception failure) { throw blocked("snapshotAudit"); }
    }

    static String snapshotHash(String rows, SortedMap<String,String> old) {
        StringBuilder material = new StringBuilder(rows);
        old.forEach((doc, hash) -> material.append(doc).append('=').append(hash).append('\n'));
        return HexFormat.of().formatHex(sha256().digest(material.toString().getBytes(StandardCharsets.UTF_8)));
    }

    private String rowSeal() throws java.io.IOException {
        try (var source = ListingRestartAudit.class.getResourceAsStream("/t05-snapshot.sql")) {
            String[] statements = new String(source.readAllBytes(), StandardCharsets.UTF_8).strip().split(";");
            var states = jdbc.queryForList(statements[0], String.class);
            var events = jdbc.queryForList(statements[1], String.class);
            if (states.size() != 120 || events.size() != 140) throw blocked("snapshotSize");
            return String.join("", states) + String.join("", events);
        }
    }

    private void counts(long live, ElasticsearchProjectionStore keyword, SpringAiMilvusDocumentStore vector) {
        if (keyword.listingCount(space) != live) throw blocked("listingKeywordCount");
        if (vector.listingCount(space) != live) throw blocked("listingVectorCount");
    }

    private Watermark scan(Consumer<Map<String, ListingProjection>> verifyPage) {
        return scan(false, rows -> {
            var page = new LinkedHashMap<String, ListingProjection>();
            rows.forEach((id, row) -> page.put(id, row.projection()));
            verifyPage.accept(Collections.unmodifiableMap(page));
        });
    }

    private Watermark scan(boolean recovering, Consumer<Map<String, Fact>> verifyPage) {
        RagHttpDeadline.checkDispatch();
        // 允许受管空间分别为空，整个账本不得为空或包含清单以外的空间。
        var populated = jdbc.queryForList("SELECT space_id FROM rag_document_state UNION SELECT space_id FROM rag_index_event",
                String.class);
        if (populated.isEmpty() || !registered.containsAll(populated)
                || !jdbc.queryForList(INVALID_EVENTS, space.spaceId()).isEmpty()) throw blocked("listingEvents");
        long events = jdbc.queryForObject("SELECT COUNT(*) FROM rag_index_event WHERE space_id=?", Long.class, space.spaceId());
        var digest = sha256();
        long live = 0;
        long deleted = 0;
        long pending = 0;
        String last = null;
        while (true) {
            RagHttpDeadline.checkDispatch();
            // 沿 (space_id, document_id) 主键续页，按空间逐一核对实际数量。
            String sql = PAGE + (last == null ? "" : " AND d.document_id>?") + " ORDER BY d.document_id LIMIT ?";
            var rows = jdbc.query(sql, (rs, n) -> projection(rs, recovering),
                    last == null ? new Object[]{space.spaceId(), PAGE_SIZE} : new Object[]{space.spaceId(), last, PAGE_SIZE});
            if (rows.isEmpty()) break;
            var page = new LinkedHashMap<String, Fact>();
            for (var fact : rows) {
                var row = fact.projection();
                last = row.document().documentId();
                if (page.put(last, fact) != null) throw blocked("listingDocuments");
                if (fact.pending()) pending++;
                if (row.deleted()) deleted++; else live++;
                digest.update(row.document().canonicalPayload().getBytes(StandardCharsets.UTF_8));
                digest.update((byte) 0);
                if (row.vectorDigest() != null) digest.update(row.vectorDigest().getBytes(StandardCharsets.US_ASCII));
                if (recovering) digest.update(fact.control().getBytes(StandardCharsets.UTF_8));
            }
            verifyPage.accept(Collections.unmodifiableMap(page));
        }
        if ((events == 0) != (live + deleted == 0) || live + deleted != jdbc.queryForObject(
                "SELECT COUNT(*) FROM rag_document_state WHERE space_id=?", Long.class, space.spaceId())) {
            throw blocked("listingDocuments");
        }
        return new Watermark(live, deleted, events, pending, HexFormat.of().formatHex(digest.digest()));
    }

    private Fact projection(ResultSet rs, boolean recovering) throws SQLException {
        if (!binding.equals(rs.getString("listing_binding_sha256")) || !space.spaceId().equals(rs.getString("space_id"))
                || !space.schemaVersion().equals(rs.getString("schema_version"))) throw blocked("listingBinding");
        long version = rs.getLong("latest_revision");
        boolean pending = !"APPLIED".equals(rs.getString("state"));
        boolean keyword = version == rs.getLong("keyword_applied_revision");
        boolean vectorApplied = version == rs.getLong("vector_applied_revision");
        if (recovering && pending) {
            validatePending(rs, version, keyword, vectorApplied);
        } else if (version <= 0 || pending || !"APPLIED".equals(rs.getString("event_state"))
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
                || (deleted ? vector != null : vector == null ? vectorApplied : !vector.matches("[0-9a-f]{64}"))) {
            throw blocked("listingEvent");
        }
        var projection = new ListingProjection(new IndexDocument(event, payload), vector);
        String control = pending ? String.join("|", rs.getString("state"), rs.getString("event_state"),
                rs.getString("keyword_applied_revision"), rs.getString("vector_applied_revision"),
                rs.getString("keyword_error"), rs.getString("vector_error"), rs.getString("keyword_attempts"),
                rs.getString("vector_attempts"), rs.getString("keyword_next_retry_at"), rs.getString("vector_next_retry_at")) : "";
        return new Fact(projection, keyword, vectorApplied, pending, control);
    }

    private record Fact(ListingProjection projection, boolean keyword, boolean vector, boolean pending, String control) { }
    private record Watermark(long live, long deleted, long events, long pending, String digest) { }

    // 只有恢复实例允许以下中间状态。普通重启仍只接受两路全部应用的账本。
    private static void validatePending(ResultSet rs, long version, boolean keyword, boolean vector) throws SQLException {
        String state = rs.getString("state");
        String eventState = rs.getString("event_state");
        if (version <= 0 || !Set.of("ACCEPTED", "APPLYING", "RETRY_PENDING").contains(state)
                || !(state.equals(eventState) || ("APPLYING".equals(state)
                && ("ACCEPTED".equals(eventState) || "RETRY_PENDING".equals(eventState))))) throw blocked("listingState");
        String firstError = null;
        for (String side : List.of("keyword", "vector")) {
            long applied = rs.getLong(side + "_applied_revision");
            int attempts = rs.getInt(side + "_attempts");
            String error = rs.getString(side + "_error");
            var retry = rs.getTimestamp(side + "_next_retry_at");
            if (applied < 0 || applied > version || attempts < 0 || attempts > RagIndexWorker.MAX_RETRIES + 1) {
                throw blocked("listingWatermark");
            }
            if (error == null) {
                if (retry != null || (applied != version && attempts != 0)) throw blocked("listingRetry");
            } else {
                if (firstError == null) firstError = error;
                if (applied != 0 || attempts == 0 || (retry != null) != (attempts <= RagIndexWorker.MAX_RETRIES)
                        || "ACCEPTED".equals(state)) throw blocked("listingRetry");
                RagErrorCode.valueOf(error);
            }
        }
        if (!Objects.equals(firstError, rs.getString("error_code"))
                || ("RETRY_PENDING".equals(state) && (keyword && vector || firstError == null))) {
            throw blocked("listingRetry");
        }
    }

    void verifyRecoveryLedger() {
        try {
            long deadline = RagHttpDeadline.capture(Duration.ofMinutes(2));
            try (var ignored = RagHttpDeadline.until(deadline, () -> RagHttpDeadline.remainingNanos(deadline))) {
                scan(true, page -> { });
                RagHttpDeadline.remainingNanos(deadline);
            }
        } catch (RagException failure) { throw failure; }
        catch (RuntimeException invalid) { throw blocked("listingAudit"); }
    }

    /** 只保留待补偿事件的核验摘要与物理版本，不缓存正文。 */
    record Ticket(String fingerprint, Optional<IndexSink.StoredRevision> keyword,
                  Optional<IndexSink.StoredRevision> vector) { }

    // 无待办时复用正式重启的全部只读检查。
    Map<String, Ticket> recoveryPlan(ElasticsearchProjectionStore keyword, SpringAiMilvusDocumentStore vector) {
        var before = scan(true, page -> { });
        if (before.pending() == 0) {
            verify(keyword, vector);
            return Map.of();
        }
        var pending = new HashMap<String, Ticket>();
        long[] counts = new long[2];
        long keywordCount = keyword.listingCount(space);
        long vectorCount = vector.listingCount(space);
        var checked = scan(true, page -> {
            var keywords = new LinkedHashMap<String, ListingProjection>();
            var vectors = new LinkedHashMap<String, ListingProjection>();
            page.forEach((id, fact) -> {
                var item = fact.projection();
                Optional<IndexSink.StoredRevision> text = fact.keyword() ? Optional.empty() : lag(keyword, item);
                Optional<IndexSink.StoredRevision> embedding = fact.vector() ? Optional.empty() : lag(vector, item);
                if (fact.pending()) pending.put(item.document().eventId(), new Ticket(fingerprint(fact), text, embedding));
                if (fact.keyword()) keywords.put(id, item);
                if (fact.vector()) vectors.put(id, item);
                if (fact.keyword() ? !item.deleted() : text.isPresent()) counts[0]++;
                if (fact.vector() ? !item.deleted() : embedding.isPresent()) counts[1]++;
            });
            if (!keywords.isEmpty()) keyword.verifyListingPage(space, keywords);
            if (!vectors.isEmpty()) vector.verifyListingPage(space, vectors);
        });
        if (!before.equals(checked) || !before.equals(scan(true, page -> { }))
                || keywordCount != counts[0] || vectorCount != counts[1]
                || keyword.listingCount(space) != keywordCount || vector.listingCount(space) != vectorCount) {
            throw blocked("listingChanged");
        }
        return Map.copyOf(pending);
    }

    private Optional<IndexSink.StoredRevision> lag(IndexSink sink, ListingProjection item) {
        var document = item.document();
        var stored = sink.inspect(space.spaceId(), document.documentId());
        if (stored.isEmpty()) return stored;
        var old = stored.get();
        // 禁止以旧事件覆盖较新投影，较早的记录必须能追溯到同一文档的历史上架事件。
        if (old.tombstone() || old.revision() > document.revision() || old.revision() < 1
                || (old.revision() == document.revision() && (item.deleted() || !document.contentHash().equals(old.contentHash())))) {
            throw blocked("listingForeignRevision");
        }
        if (old.revision() < document.revision()) {
            var history = jdbc.queryForList("SELECT canonical_payload FROM rag_index_event WHERE space_id=? "
                            + "AND document_id=? AND revision=? AND content_hash=? AND operation='UPSERT' AND state='STALE' LIMIT 1",
                    String.class, space.spaceId(), document.documentId(), old.revision(), old.contentHash());
            if (history.isEmpty()) throw blocked("listingForeignRevision");
            var previous = codec.decode(history.get(0));
            if (!space.spaceId().equals(previous.spaceId()) || !document.documentId().equals(previous.documentId())
                    || previous.operation() != RagIndexOperation.UPSERT || previous.revision() != old.revision()
                    || !previous.contentHash().equals(old.contentHash()) || !space.schemaVersion().equals(previous.schemaVersion())) {
                throw blocked("listingForeignRevision");
            }
            document = new IndexDocument(previous, history.get(0));
        }
        // 未确认的向量仅用于校验物理记录归属，不能因此补登记同版向量摘要。
        String digest = old.revision() == item.document().revision() && item.vectorDigest() != null
                ? item.vectorDigest() : old.vectorDigest();
        verifyOne(sink, new ListingProjection(document, digest));
        return stored;
    }

    private void verifyOne(IndexSink sink, ListingProjection projection) {
        var page = Map.of(projection.document().documentId(), projection);
        if (sink instanceof ElasticsearchProjectionStore keyword) keyword.verifyListingPage(space, page);
        else if (sink instanceof SpringAiMilvusDocumentStore vector) vector.verifyListingPage(space, page);
        else throw blocked("listingBackend");
    }

    IndexDocument recheckLocked(LedgerDocument locked, Ticket expected, ElasticsearchProjectionStore keyword,
            SpringAiMilvusDocumentStore vector) {
        var fact = jdbc.queryForObject(PAGE + " AND d.document_id=?", (rs, n) -> projection(rs, true),
                space.spaceId(), locked.documentId);
        if (fact == null || !fact.pending() || !fingerprint(fact).equals(expected.fingerprint())) throw blocked("listingChanged");
        // 核验与授权重放之间发生的单路变化也必须停下，不能将健康侧缺失误记为双路完成。
        var item = fact.projection();
        if (fact.keyword()) verifyOne(keyword, item);
        else if (!expected.keyword().equals(lag(keyword, item))) throw blocked("listingChanged");
        if (fact.vector()) verifyOne(vector, item);
        else if (!expected.vector().equals(lag(vector, item))) throw blocked("listingChanged");
        return item.document();
    }

    private static String fingerprint(Fact fact) {
        var item = fact.projection();
        return HexFormat.of().formatHex(sha256().digest((item.document().canonicalPayload() + "\n"
                + item.vectorDigest() + "\n" + fact.control()).getBytes(StandardCharsets.UTF_8)));
    }

    private static MessageDigest sha256() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    private static RagException blocked(String field) {
        return new RagException(RagErrorCode.SPACE_NOT_READY, field);
    }
}
