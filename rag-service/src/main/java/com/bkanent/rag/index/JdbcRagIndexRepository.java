package com.bkanent.rag.index;

import com.bkanent.common.rag.RagErrorCode;
import com.bkanent.common.rag.RagException;
import com.bkanent.common.rag.RagIndexState;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.PreparedStatementCallback;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** All external values are JDBC parameters; table/column names are fixed control-schema names. */
public final class JdbcRagIndexRepository {
    static final int VISIBILITY_BATCH_SIZE = 100;
    private static final String DOCUMENT_SQL = "SELECT * FROM rag_document_state WHERE space_id=? AND document_id=?";
    // KI-430 可见性读取不需要事件、载荷、重试和对账时间。状态变更及管理查询仍读取完整账本。
    private static final String VISIBILITY_SQL = "SELECT space_id,document_id,latest_revision,latest_hash,"
            + "schema_version,tombstone,state,keyword_applied_revision,vector_applied_revision,keyword_error,vector_error"
            + " FROM rag_document_state WHERE space_id=? AND document_id";
    private static final String VISIBILITY_POINT = VISIBILITY_SQL + "=?";
    private static final String LISTING_VISIBLE = " AND listing_binding_sha256=?"
            + " AND listing_vector_sha256 REGEXP '^[0-9a-f]{64}$' AND keyword_error IS NULL AND vector_error IS NULL";
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final String listingBinding;
    private final Set<String> boundSpaces;
    private final ListingRecovery recovery;

    public JdbcRagIndexRepository(DataSource dataSource) {
        this(dataSource, null);
    }

    public JdbcRagIndexRepository(DataSource dataSource, String listingBinding) {
        this(dataSource, listingBinding, null);
    }

    public JdbcRagIndexRepository(DataSource dataSource, String listingBinding, ListingRecovery recovery) {
        this(dataSource, listingBinding, recovery, Set.of("listing.knowledge"));
    }

    public JdbcRagIndexRepository(DataSource dataSource, String listingBinding, ListingRecovery recovery, Set<String> boundSpaces) {
        this(dataSource, listingBinding, recovery, boundSpaces, false);
    }

    private final boolean snapshot;

    public JdbcRagIndexRepository(DataSource dataSource, String listingBinding, ListingRecovery recovery,
                                  Set<String> boundSpaces, boolean snapshot) {
        this.snapshot = snapshot;
        this.boundSpaces = Set.copyOf(boundSpaces);
        this.listingBinding = listingBinding;
        this.recovery = recovery;
        this.jdbc = new JdbcTemplate(dataSource);
        this.jdbc.setQueryTimeout(5);
        this.transaction = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.transaction.setTimeout(30);
    }

    <T> T committed(java.util.function.Supplier<T> action) {
        // 提交、人工重放和后台补偿共用此事务入口，只读快照不得修正负例。
        if (snapshot) throw new RagException(RagErrorCode.FORBIDDEN, "snapshot");
        return transaction.execute(status -> action.get());
    }

    LedgerDocument lock(String space, String id, boolean create, Instant now) {
        if (listingBinding != null) {
            if (!boundSpaces.contains(space)) throw new RagException(RagErrorCode.SPACE_NOT_READY, "listingBinding");
            // 首次占位与业务事件同事务提交。重复提交不能覆盖已有绑定或补认历史空值。
            if (create) {
                jdbc.update("INSERT INTO rag_document_state (space_id,document_id,updated_at,listing_binding_sha256) "
                        + "VALUES (?,?,?,?) ON DUPLICATE KEY UPDATE document_id=document_id", space, id, timestamp(now), listingBinding);
            }
            return jdbc.query(DOCUMENT_SQL + " FOR UPDATE", (rs, row) -> {
                if (!listingBinding.equals(rs.getString("listing_binding_sha256"))) {
                    throw new RagException(RagErrorCode.SPACE_NOT_READY, "listingBinding");
                }
                var doc = DOCUMENT_MAPPER.mapRow(rs, row);
                doc.vectorDigest = rs.getString("listing_vector_sha256");
                return doc;
            }, space, id).stream().findFirst().orElse(null);
        }
        if (create) {
            jdbc.update("INSERT INTO rag_document_state (space_id,document_id,updated_at) VALUES (?,?,?) "
                    + "ON DUPLICATE KEY UPDATE document_id=document_id", space, id, timestamp(now));
        }
        return jdbc.query("SELECT * FROM rag_document_state WHERE space_id=? AND document_id=? FOR UPDATE",
                DOCUMENT_MAPPER, space, id).stream().findFirst().orElse(null);
    }

    Optional<LedgerDocument> document(String space, String id) {
        return jdbc.query(DOCUMENT_SQL, DOCUMENT_MAPPER, space, id).stream().findFirst();
    }

    record VisibilityRow(String spaceId, String documentId, long revision, String hash, String schemaVersion,
                         boolean tombstone, RagIndexState state, long keywordRevision, long vectorRevision) { }

    private static final RowMapper<VisibilityRow> VISIBILITY_MAPPER = (rs, row) -> {
        // 保留原有错误枚举校验，损坏的账本行不能因裁剪列而放行。
        try {
            error(rs.getString(10));
            error(rs.getString(11));
            return new VisibilityRow(rs.getString(1), rs.getString(2), rs.getLong(3), rs.getString(4),
                    rs.getString(5), rs.getBoolean(6), RagIndexState.valueOf(rs.getString(7)), rs.getLong(8), rs.getLong(9));
        } catch (IllegalArgumentException invalid) {
            throw RagIndexService.ledgerUnavailable();
        }
    };

    Optional<VisibilityRow> visibility(String space, String id) {
        // 启动核验只证明当时的状态。后续可见性仍须匹配当前实例及已确认的向量写入。
        if (listingBinding != null) {
            return jdbc.query(VISIBILITY_POINT + LISTING_VISIBLE, VISIBILITY_MAPPER, space, id, listingBinding)
                    .stream().findFirst();
        }
        return jdbc.query(VISIBILITY_POINT, VISIBILITY_MAPPER, space, id).stream().findFirst();
    }

    List<Optional<VisibilityRow>> readIndividually(String space, List<String> ids) {
        if (ids.isEmpty()) return List.of();
        if (ids.size() == 1) return List.of(visibility(space, ids.get(0)));
        if (ids.size() > VISIBILITY_BATCH_SIZE) throw new IllegalArgumentException("账本读取超出单批上限");
        PreparedStatementCallback<List<Optional<VisibilityRow>>> read = statement -> {
            // KI-430 只在自动提交时复用连接。不建立跨命中的事务快照，每次执行前关闭上一份结果集。
            int count = statement.getConnection().getAutoCommit() ? ids.size() : 1;
            var rows = new ArrayList<Optional<VisibilityRow>>(ids.size());
            statement.setString(1, space);
            if (listingBinding != null) statement.setString(3, listingBinding);
            for (int i = 0; i < count; i++) {
                if (Thread.currentThread().isInterrupted()) throw new RagException(RagErrorCode.TIMEOUT);
                statement.setString(2, ids.get(i));
                try (var rs = statement.executeQuery()) {
                    rows.add(rs.next() ? Optional.of(VISIBILITY_MAPPER.mapRow(rs, 0)) : Optional.empty());
                }
            }
            return rows;
        };
        var rows = java.util.Objects.requireNonNull(jdbc.execute(
                listingBinding == null ? VISIBILITY_POINT : VISIBILITY_POINT + LISTING_VISIBLE, read));
        // 非自动提交只读首条，归还连接后沿用逐次借还。任何一条执行失败都不回退重试。
        for (int i = rows.size(); i < ids.size(); i++) {
            if (Thread.currentThread().isInterrupted()) throw new RagException(RagErrorCode.TIMEOUT);
            rows.add(visibility(space, ids.get(i)));
        }
        return rows;
    }

    List<VisibilityRow> visibleRows(String space, List<String> ids) {
        if (ids.isEmpty()) return List.of();
        if (ids.size() > VISIBILITY_BATCH_SIZE) throw new IllegalArgumentException("账本读取超出单批上限");
        // 只有占位符数量随批次改变，空间和文档标识始终按参数绑定。
        String placeholders = String.join(",", Collections.nCopies(ids.size(), "?"));
        String sql = VISIBILITY_SQL + " IN (" + placeholders + ")";
        return jdbc.query(listingBinding == null ? sql : sql + LISTING_VISIBLE, statement -> {
            statement.setString(1, space);
            for (int i = 0; i < ids.size(); i++) statement.setString(i + 2, ids.get(i));
            if (listingBinding != null) statement.setString(ids.size() + 2, listingBinding);
        }, VISIBILITY_MAPPER);
    }

    Optional<EventRow> event(String eventId) {
        return jdbc.query("SELECT * FROM rag_index_event WHERE event_id=?", EVENT_MAPPER, eventId)
                .stream().findFirst();
    }

    Optional<EventRow> revision(String space, String documentId, long revision) {
        return jdbc.query("SELECT * FROM rag_index_event WHERE space_id=? AND document_id=? AND revision=? "
                        + "AND state<>'CONFLICT' ORDER BY received_at,event_id LIMIT 1",
                EVENT_MAPPER, space, documentId, revision).stream().findFirst();
    }

    void insert(EventRow event, Instant created, Instant received) {
        jdbc.update("INSERT INTO rag_index_event (event_id,space_id,document_id,revision,content_hash,payload_hash,"
                        + "schema_version,operation,canonical_payload,state,error_code,created_at,received_at) "
                        + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)",
                event.eventId(), event.spaceId(), event.documentId(), event.revision(), event.hash(),
                event.payloadHash(), event.schemaVersion(), event.operation(), event.payload(),
                event.state().name(), name(event.error()), timestamp(created), timestamp(received));
    }

    void save(LedgerDocument d, Instant now) {
        String sql = "UPDATE rag_document_state SET latest_revision=?,latest_hash=?,latest_payload_hash=?,"
                        + "latest_event_id=?,schema_version=?,tombstone=?,state=?,keyword_applied_revision=?,"
                        + "vector_applied_revision=?,keyword_attempts=?,vector_attempts=?,keyword_error=?,vector_error=?,"
                        + "keyword_next_retry_at=?,vector_next_retry_at=?,reconcile_at=?,updated_at=?";
        var values = new ArrayList<Object>();
        Collections.addAll(values,
                d.revision, d.hash, d.payloadHash, d.eventId, d.schemaVersion, d.tombstone, d.state.name(),
                d.keywordRevision, d.vectorRevision, d.keywordAttempts, d.vectorAttempts,
                name(d.keywordError), name(d.vectorError), timestamp(d.keywordRetry), timestamp(d.vectorRetry),
                timestamp(d.reconcileAt), timestamp(now));
        if (listingBinding != null) {
            sql += ",listing_vector_sha256=?";
            values.add(d.vectorDigest);
        }
        Collections.addAll(values, d.spaceId, d.documentId);
        jdbc.update(sql + " WHERE space_id=? AND document_id=?", values.toArray());
    }

    boolean boundListing() { return listingBinding != null; }
    ListingRecovery recovery() { return recovery; }

    void requireNormalMode() {
        if (snapshot || recovery != null) throw new RagException(RagErrorCode.SPACE_NOT_READY, "listingRecovery");
    }

    void markRevision(LedgerDocument d) {
        jdbc.update("UPDATE rag_index_event SET state=?,error_code=? WHERE space_id=? AND document_id=? "
                        + "AND revision=? AND payload_hash=? AND state NOT IN ('CONFLICT','STALE')",
                d.state.name(), name(d.keywordError != null ? d.keywordError : d.vectorError),
                d.spaceId, d.documentId, d.revision, d.payloadHash);
    }

    void staleOlder(LedgerDocument d) {
        jdbc.update("UPDATE rag_index_event SET state='STALE',error_code=NULL WHERE space_id=? AND document_id=? "
                + "AND revision<? AND state<>'CONFLICT'", d.spaceId, d.documentId, d.revision);
    }

    List<DocumentKey> pending(Instant now, int limit) {
        return jdbc.query("SELECT space_id,document_id FROM rag_document_state WHERE latest_revision>0 AND "
                        + "(state='ACCEPTED' OR state='APPLYING' OR (state='RETRY_PENDING' AND "
                        + "((keyword_next_retry_at IS NOT NULL AND keyword_next_retry_at<=?) OR "
                        + "(vector_next_retry_at IS NOT NULL AND vector_next_retry_at<=?)))) "
                        + "ORDER BY updated_at,space_id,document_id LIMIT ?",
                (rs, row) -> new DocumentKey(rs.getString(1), rs.getString(2)),
                timestamp(now), timestamp(now), limit);
    }

    List<DocumentKey> reconciliation(Instant now, int limit) {
        return jdbc.query("SELECT space_id,document_id FROM rag_document_state WHERE state='APPLIED' "
                        + "AND (reconcile_at IS NULL OR reconcile_at<=?) ORDER BY updated_at,space_id,document_id LIMIT ?",
                (rs, row) -> new DocumentKey(rs.getString(1), rs.getString(2)), timestamp(now), limit);
    }

    private static final RowMapper<EventRow> EVENT_MAPPER = (rs, row) -> new EventRow(
            rs.getString("event_id"), rs.getString("space_id"), rs.getString("document_id"),
            rs.getLong("revision"), rs.getString("content_hash"), rs.getString("payload_hash"),
            rs.getString("schema_version"), rs.getString("operation"), rs.getString("canonical_payload"),
            RagIndexState.valueOf(rs.getString("state")), error(rs.getString("error_code")));

    private static final RowMapper<LedgerDocument> DOCUMENT_MAPPER = (rs, row) -> {
        LedgerDocument d = new LedgerDocument();
        d.spaceId = rs.getString("space_id");
        d.documentId = rs.getString("document_id");
        d.revision = rs.getLong("latest_revision");
        d.hash = rs.getString("latest_hash");
        d.payloadHash = rs.getString("latest_payload_hash");
        d.eventId = rs.getString("latest_event_id");
        d.schemaVersion = rs.getString("schema_version");
        d.tombstone = rs.getBoolean("tombstone");
        d.state = RagIndexState.valueOf(rs.getString("state"));
        d.keywordRevision = rs.getLong("keyword_applied_revision");
        d.vectorRevision = rs.getLong("vector_applied_revision");
        d.keywordAttempts = rs.getInt("keyword_attempts");
        d.vectorAttempts = rs.getInt("vector_attempts");
        d.keywordError = error(rs.getString("keyword_error"));
        d.vectorError = error(rs.getString("vector_error"));
        d.keywordRetry = instant(rs, "keyword_next_retry_at");
        d.vectorRetry = instant(rs, "vector_next_retry_at");
        d.reconcileAt = instant(rs, "reconcile_at");
        return d;
    };

    private static RagErrorCode error(String value) { return value == null ? null : RagErrorCode.valueOf(value); }
    private static String name(Enum<?> value) { return value == null ? null : value.name(); }
    private static Timestamp timestamp(Instant value) { return value == null ? null : Timestamp.from(value); }
    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp value = rs.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }

    record DocumentKey(String spaceId, String documentId) { }
    record EventRow(String eventId, String spaceId, String documentId, long revision, String hash,
                    String payloadHash, String schemaVersion, String operation, String payload,
                    RagIndexState state, RagErrorCode error) {
        @Override public String toString() { return "EventRow[revision=" + revision + ", state=" + state + "]"; }
    }
}
