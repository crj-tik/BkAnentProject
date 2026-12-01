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
                                      String type, ManagedDraft row, Instant submittedAt) {
        var facts = row.draft();
        String uuid = UUID.randomUUID().toString();
        int count = jdbc.update("""
                INSERT INTO listing_application(application_id,listing_id,type,submitted_version,delist_record_id,
                    snapshot_version,actor_user_id,request_id,request_hash,owner_customer_id,title,address,layout,
                    area,asking_price_yuan,submitted_at,status,submitted_owner_user_id,submitted_broker_id,binding_recorded)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,'PENDING',?,?,1)
                """, uuid, id, type, row.version(), row.snapshot().delistRecordId(), row.snapshot().listingVersion(),
                actor, request.requestId(), hash, facts.ownerCustomerId(), facts.title(), facts.address(), facts.layout(),
                facts.area(), facts.askingPriceYuan(), Timestamp.from(submittedAt), row.ownerUserId(), row.brokerId());
        if (count != 1) throw new IllegalStateException("Listing application was not inserted");
        return get(id, uuid, true); // Use the database's precision on both first delivery and replay.
    }

    ListingApplicationResponse get(long id, String uuid, boolean originalReceipt) {
        var rows = jdbc.query("""
                SELECT application_id,listing_id,type,submitted_version,delist_record_id,snapshot_version,
                       actor_user_id,request_id,submitted_at,status,owner_customer_id,title,address,layout,area,asking_price_yuan
                FROM listing_application WHERE listing_id=? AND application_id=?
                """, (rs, n) -> response(rs, originalReceipt), id, uuid);
        if (rows.isEmpty()) throw new RagException(RagErrorCode.NOT_FOUND);
        return rows.get(0);
    }

    private static ListingApplicationResponse response(ResultSet rs, boolean originalReceipt) throws SQLException {
        var facts = new ListingApplicationResponse.Facts(rs.getString("owner_customer_id"), rs.getString("title"),
                rs.getString("address"), rs.getString("layout"), rs.getBigDecimal("area").toPlainString(),
                rs.getBigDecimal("asking_price_yuan").toPlainString());
        return new ListingApplicationResponse(rs.getString("application_id"), rs.getString("listing_id"),
                rs.getString("type"), rs.getString("submitted_version"), rs.getString("delist_record_id"),
                rs.getString("snapshot_version"), rs.getString("actor_user_id"), rs.getString("request_id"),
                rs.getTimestamp("submitted_at").toInstant().toString(), originalReceipt ? "PENDING" : rs.getString("status"), facts);
    }
}
