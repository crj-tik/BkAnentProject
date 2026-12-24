package com.bkanent.rag.evaluation;

import com.bkanent.common.rag.*;
import com.bkanent.rag.index.*;
import org.h2.jdbcx.JdbcDataSource;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.*;

import static com.bkanent.rag.evaluation.RagDataset.*;
import static org.junit.jupiter.api.Assertions.*;

/** 仅首次装入开发组。回退与恢复必须重开同一份文件账本和两份独立的模拟后端。 */
final class IndexContinuity implements AutoCloseable {
    private static final String ID = "listing:925000001";
    private final Connection lifetime;
    private final JdbcTemplate jdbc;
    private final List<LocalSink> sinks;
    private final RagIndexWorker worker;
    private final Listing listing;
    private final String expected;
    final RagIndexService ledger;

    IndexContinuity(Path root, boolean first, Path backup) throws Exception {
        expected = digest(backup);
        Path database = root.resolve("ledger");
        assertEquals(!first, Files.exists(root.resolve("ledger.mv.db")));
        var source = new JdbcDataSource();
        source.setURL("jdbc:h2:file:" + database.toAbsolutePath().toString().replace('\\', '/')
                + ";MODE=MySQL" + (first ? "" : ";IFEXISTS=TRUE"));
        lifetime = source.getConnection();
        jdbc = new JdbcTemplate(source);
        if (first) seed(backup);
        var repository = new JdbcRagIndexRepository(source);
        ledger = new RagIndexService(repository);
        sinks = Arrays.stream(IndexSink.Backend.values()).map(b -> new LocalSink(root.resolve(b.name() + ".json"), b)).toList();
        worker = new RagIndexWorker(repository, List.copyOf(sinks));
        listing = new Listing(ID, "T25", 0, 0, List.of(revision(1), revision(2), revision(3)));
        watermarks();
    }

    private static Revision revision(int n) {
        var op = n == 3 ? RagIndexOperation.DELETE : RagIndexOperation.UPSERT;
        var doc = n == 3 ? null : new RagDocument("LISTING", "925000001", "本地回切样本" + n,
                Map.of("listingId", RagValue.string("925000001"), "active", RagValue.bool(true)));
        return new Revision("t25-event-" + n, CLOCK.plusSeconds(n).toString(), n, op,
                RagCanonicalHash.documentHash(op, doc), doc);
    }

    private void seed(Path backup) throws IOException {
        // 复用受管表结构，绝不连接或重置外部数据库。
        String ddl = Files.readString(Path.of("../sql/migrations/20261012_rag_control.sql"))
                .replaceAll("(?m)^--.*$", "").replaceAll("CREATE DATABASE[^;]*;", "")
                .replace("USE bk_rag;", "").replace(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin", "");
        for (String sql : ddl.split(";")) if (!sql.isBlank()) jdbc.execute(sql);
        for (var row : JSON.readTree(backup.toFile())) {
            jdbc.update("""
                    INSERT INTO rag_document_state (space_id, document_id, latest_revision, latest_hash,
                        schema_version, tombstone, state, keyword_applied_revision, vector_applied_revision, updated_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, CURRENT_TIMESTAMP)
                    """, row.required("SPACE_ID").asText(), row.required("DOCUMENT_ID").asText(),
                    row.required("LATEST_REVISION").asLong(), row.required("LATEST_HASH").asText(),
                    row.required("SCHEMA_VERSION").asText(), row.required("TOMBSTONE").asBoolean(),
                    row.required("STATE").asText(), row.required("KEYWORD_APPLIED_REVISION").asLong(),
                    row.required("VECTOR_APPLIED_REVISION").asLong());
        }
    }

    String watermarks() throws IOException {
        var rows = jdbc.queryForList("""
                SELECT space_id, document_id, latest_revision, latest_hash, schema_version, tombstone,
                       state, keyword_applied_revision, vector_applied_revision
                FROM rag_document_state WHERE document_id<>? ORDER BY space_id, document_id
                """, ID);
        assertEquals(120, rows.size());
        String actual = digest(JSON.writeValueAsBytes(rows));
        assertEquals(expected, actual);
        return actual;
    }

    void submit(RagBaselineClient client, int revision) {
        client.submit(listing, revision);
    }

    void apply() {
        worker.apply(SPACE, ID);
    }

    Map<String, Object> observe(RagBaselineClient client, int accepted, int applied) throws Exception {
        var status = Objects.requireNonNull(client.status(ID));
        var target = listing.history().get(accepted - 1);
        assertEquals(target.eventId(), status.eventId());
        assertEquals(target.contentHash(), status.contentHash());
        assertEquals(accepted, status.latestAcceptedRevision());
        assertEquals(accepted, status.revision());
        assertEquals(accepted == 3, status.tombstone());
        assertEquals(applied == accepted ? RagIndexState.APPLIED : RagIndexState.ACCEPTED, status.state());
        assertNull(status.errorCode());
        assertEquals(applied, status.keyword().appliedRevision());
        assertEquals(applied, status.vector().appliedRevision());
        // 逐个核对历史事件，禁止靠重新灌入最新文档掩盖回退丢失的写入。
        var ids = jdbc.queryForList("SELECT event_id FROM rag_index_event ORDER BY revision", String.class);
        assertEquals(listing.history().stream().limit(accepted).map(Revision::eventId).toList(), ids);
        for (var sink : sinks) {
            var stored = sink.inspect(SPACE, ID).orElseThrow();
            assertEquals(applied, stored.revision());
            assertEquals(listing.history().get(applied - 1).contentHash(), stored.contentHash());
            assertEquals(applied == 3, stored.tombstone());
        }
        return Map.of("accepted", status.latestAcceptedRevision(), "keyword", status.keyword().appliedRevision(),
                "vector", status.vector().appliedRevision(), "tombstone", status.tombstone(), "state", status.state(),
                "events", ids, "watermarks", watermarks());
    }

    private record LocalSink(Path file, Backend backend) implements IndexSink {
        @Override public Optional<StoredRevision> inspect(String space, String id) {
            assertEquals(SPACE, space);
            assertEquals(ID, id);
            try {
                return Files.exists(file) ? Optional.of(JSON.readValue(file.toFile(), StoredRevision.class))
                        : Optional.empty();
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
        }

        @Override public void upsert(IndexDocument document) { write(document, false); }
        @Override public void delete(IndexDocument document) { write(document, true); }

        private void write(IndexDocument document, boolean deleted) {
            long previous = inspect(document.spaceId(), document.documentId()).map(StoredRevision::revision).orElse(0L);
            assertEquals(previous + 1, document.revision());
            try {
                JSON.writeValue(file.toFile(), new StoredRevision(document.revision(), document.contentHash(), deleted));
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
        }
    }

    @Override public void close() throws Exception {
        worker.close();
        lifetime.close();
    }
}
