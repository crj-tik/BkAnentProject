package com.bkanent.listing.service;

import com.bkanent.common.rag.RagErrorCode;
import com.bkanent.common.rag.RagException;
import com.bkanent.listing.model.ListingApplicationRequest;
import com.bkanent.listing.model.ListingApplicationResponse;
import com.bkanent.listing.service.ListingDelistService.ManagedDraft;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import com.bkanent.listing.model.ListingApplicationQueuePage;
import java.util.UUID;

/** All calls run inside the caller's authorized read or write transaction. No live draft joins in receipts. */
final class ListingApplicationStore {
    private final JdbcTemplate jdbc;

    ListingApplicationStore(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    ListingApplicationResponse replay(long id, long actor, String requestId, byte[] hash) {
        var prior = jdbc.query("""
                SELECT listing_id,request_hash,application_id FROM listing_application
                WHERE actor_user_id=? AND request_id=?
                """, (rs, n) -> {
            if (rs.getLong("listing_id") != id || !Arrays.equals(hash, rs.getBytes("request_hash"))) {
                throw ListingDelistConflict.REQUEST_ID_CONFLICT.failure();
            }
            return rs.getString("application_id");
        }, actor, requestId);
        return prior.isEmpty() ? null : get(id, prior.get(0), true);
    }

    void rejectPending(long id) {
        if (!jdbc.queryForList("SELECT application_id FROM listing_application WHERE active_listing_id=?",
                String.class, id).isEmpty()) throw new ListingApplicationConflict("LISTING_APPLICATION_PENDING");
    }

    ListingApplicationResponse insert(long id, long actor, ListingApplicationRequest request, byte[] hash,
                                      String type, ManagedDraft row, Instant submittedAt, long ownerIdentityRevision, Long submittedCompanyId) {
        var facts = row.draft();
        String uuid = UUID.randomUUID().toString();
        boolean incomparable = "RELIST".equals(type) && !row.relistCycleAvailable();
        Long observedCycle = row.currentDelistRecordId();
        int count = jdbc.update("""
                INSERT INTO listing_application(application_id,listing_id,type,submitted_version,delist_record_id,
                    snapshot_version,actor_user_id,request_id,request_hash,owner_customer_id,title,address,layout,
                    area,asking_price_yuan,submitted_at,status,submitted_owner_user_id,submitted_broker_id,binding_recorded,submitted_company_id,
                    history_incomparable,incomparable_delist_record_id,owner_identity_revision)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,'PENDING',?,?,1,?,?,?,?)
                """, uuid, id, type, row.version(), incomparable ? null : observedCycle,
                row.relistCycleAvailable() ? row.snapshot().listingVersion() : null,
                actor, request.requestId(), hash, facts.ownerCustomerId(), facts.title(), facts.address(), facts.layout(),
                facts.area(), facts.askingPriceYuan(), Timestamp.from(submittedAt), row.ownerUserId(), row.brokerId(), submittedCompanyId, incomparable,
                incomparable ? observedCycle : null, ownerIdentityRevision);
        if (count != 1) throw new IllegalStateException("Listing application was not inserted");
        return get(id, uuid, true); // Use the database's precision on both first delivery and replay.
    }

    ListingApplicationResponse get(long id, String uuid, boolean originalReceipt) {
        var rows = jdbc.query("""
                SELECT application_id,listing_id,type,submitted_version,
                       COALESCE(delist_record_id,incomparable_delist_record_id) AS delist_record_id,snapshot_version,
                       actor_user_id,request_id,submitted_at,status,owner_customer_id,title,address,layout,area,asking_price_yuan,
                       history_incomparable,owner_identity_revision
                FROM listing_application WHERE listing_id=? AND application_id=?
                """, (rs, n) -> response(rs, originalReceipt), id, uuid);
        if (rows.isEmpty()) throw new RagException(RagErrorCode.NOT_FOUND);
        return rows.get(0);
    }

    Long submittedCompany(long listingId, String applicationId) {
        return jdbc.queryForObject("SELECT submitted_company_id FROM listing_application WHERE listing_id=? AND application_id=?",
                (rs, row) -> rs.getObject(1, Long.class), listingId, applicationId);
    }

    private static final String QUEUE_SCOPE = """
            FROM listing_application a JOIN listing_info l ON l.id=a.listing_id
            WHERE a.submitted_company_id=? AND a.actor_user_id<>? AND a.binding_recorded=1
              AND a.submitted_owner_user_id=l.owner_user_id AND a.submitted_owner_user_id<>?
              AND (a.submitted_broker_id=l.broker_id OR (a.submitted_broker_id IS NULL AND l.broker_id IS NULL))
              AND l.deleted=0
            """;

    boolean queueOwns(long id, String application, long company, long actor) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 " + QUEUE_SCOPE
                + " AND a.listing_id=? AND a.application_id=?)", Boolean.class, company, actor, actor, id, application));
    }

    ListingApplicationQueuePage queue(long company, long actor, String after, int limit) {
        var args = new java.util.ArrayList<Object>(List.of(company, actor, actor));
        String seek = "";
        if (after != null) {
            var anchor = jdbc.query("SELECT a.submitted_at " + QUEUE_SCOPE + " AND a.application_id=?",
                    (rs, n) -> rs.getTimestamp(1), company, actor, actor, after);
            if (anchor.size() != 1) {
                throw new com.bkanent.common.authz.AuthzException(com.bkanent.common.authz.AuthzErrorCode.PERMISSION_DENIED);
            }
            seek = " AND (a.submitted_at>? OR (a.submitted_at=? AND a.application_id>?))";
            args.addAll(List.of(anchor.get(0), anchor.get(0), after));
        }
        args.add(limit + 1);
        var rows = jdbc.query("""
                SELECT a.application_id,a.listing_id,a.type,a.submitted_version,a.submitted_at
                """ + QUEUE_SCOPE + " AND a.status='PENDING'" + seek
                + " ORDER BY a.submitted_at,a.application_id LIMIT ?", (rs, n) -> new ListingApplicationQueuePage.Item(
                rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                rs.getTimestamp(5).toInstant()), args.toArray());
        var items = List.copyOf(rows.subList(0, Math.min(rows.size(), limit)));
        return new ListingApplicationQueuePage(items, rows.size() > limit ? items.get(items.size() - 1).applicationId() : null);
    }

    private static ListingApplicationResponse response(ResultSet rs, boolean originalReceipt) throws SQLException {
        var facts = new ListingApplicationResponse.Facts(rs.getString("owner_customer_id"), rs.getString("title"),
                rs.getString("address"), rs.getString("layout"), rs.getBigDecimal("area").toPlainString(),
                rs.getBigDecimal("asking_price_yuan").toPlainString());
        return new ListingApplicationResponse(rs.getString("application_id"), rs.getString("listing_id"),
                rs.getString("type"), rs.getString("submitted_version"), rs.getString("delist_record_id"),
                rs.getString("snapshot_version"), rs.getString("actor_user_id"), rs.getString("request_id"),
                rs.getTimestamp("submitted_at").toInstant().toString(), originalReceipt ? "PENDING" : rs.getString("status"), facts,
                rs.getBoolean("history_incomparable") ? Boolean.TRUE : null, rs.getString("owner_identity_revision"));
    }
}
