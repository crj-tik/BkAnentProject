package com.bkanent.listing.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.rag.RagErrorCode;
import com.bkanent.common.rag.RagException;
import com.bkanent.listing.entity.ListingEntity;
import com.bkanent.listing.entity.ListingStatusRecordEntity;
import com.bkanent.listing.mapper.ListingMapper;
import com.bkanent.listing.mapper.ListingStatusRecordMapper;
import com.bkanent.listing.model.ListingDelistRequest;
import com.bkanent.listing.rag.ListingRagOutbox;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;

import static com.bkanent.listing.service.ListingDelistConflict.*;

/** LR-198: each real delisting captures independent facts; the responsible user's draft stays in place. */
@Service
public class ListingDelistService {
    private static final String OPERATION = "listing.delist";
    private static final String OWN = "listing.status.update.own";
    private static final Pattern REQUEST_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}");

    private final JdbcTemplate jdbc;
    private final ListingMapper listings;
    private final ListingStatusRecordMapper history;
    private final ListingCommandReceiptService receipts;
    private final ListingRagOutbox outbox;

    public ListingDelistService(JdbcTemplate jdbc, ListingMapper listings, ListingStatusRecordMapper history,
                                ListingCommandReceiptService receipts, ListingRagOutbox outbox) {
        this.jdbc = jdbc;
        this.listings = listings;
        this.history = history;
        this.receipts = receipts;
        this.outbox = outbox;
    }

    @Transactional(rollbackFor = Exception.class)
    public Receipt delist(long listingId, ListingDelistRequest request) {
        AuthzRequestScope.requireOperation(OWN);
        if (request == null || request.requestId() == null || !REQUEST_ID.matcher(request.requestId()).matches()) {
            throw new RagException(RagErrorCode.INVALID_ARGUMENT, "requestId");
        }
        if (request.expectedVersion() == null || request.expectedVersion() < 0) {
            throw new RagException(RagErrorCode.INVALID_ARGUMENT, "expectedVersion");
        }
        if (request.reason() != null && (request.reason().isBlank() || request.reason().length() > 255)) {
            throw new RagException(RagErrorCode.INVALID_ARGUMENT, "reason");
        }
        // Same lock order as every other managed writer and the index backfill.
        outbox.lock(listingId);
        var listing = listings.selectOne(new LambdaQueryWrapper<ListingEntity>()
                .eq(ListingEntity::getId, listingId).last("FOR UPDATE"));
        requireOwner(listing, OWN);
        long actor = AuthzRequestScope.actorId();
        byte[] hash = receipts.requestHash(List.of(listingId, request));
        var prior = receipts.find(actor, OPERATION, request.requestId());
        if (prior.isPresent()) {
            if (!Arrays.equals(prior.get().requestHash(), hash) || !Long.valueOf(listingId).equals(prior.get().listingId())) {
                throw REQUEST_ID_CONFLICT.failure();
            }
            // Never return the current draft or the most recent cycle for a historical retry.
            return jdbc.queryForObject("""
                    SELECT r.id,s.listing_version FROM listing_status_record r JOIN listing_delist_snapshot s
                      ON s.delist_record_id=r.id AND s.listing_id=r.listing_id
                    WHERE r.listing_id=? AND r.operator_user_id=? AND r.request_id=?
                      AND r.from_status='ON_SALE' AND r.to_status='OFFLINE'
                    """, (rs, n) -> new Receipt(listingId, request.requestId(), rs.getLong(1),
                    "OFFLINE", rs.getLong(2) + 1), listingId, actor, request.requestId());
        }
        if (!request.expectedVersion().equals(listing.getVersion())) throw LISTING_VERSION_CONFLICT.failure();
        if (!"ON_SALE".equals(listing.getStatus())) throw LISTING_NOT_ON_SALE.failure();
        if (jdbc.update("""
                UPDATE listing_info SET status='OFFLINE',version=version+1
                WHERE id=? AND deleted=0 AND status='ON_SALE' AND version=?
                """, listingId, request.expectedVersion()) != 1) throw LISTING_VERSION_CONFLICT.failure();

        // A simultaneous use of this actor/key on a different listing must roll back, not consume that listing.
        try {
            receipts.insertSameTransaction(actor, OPERATION, request.requestId(), hash, listingId, "COMPLETED");
        } catch (DuplicateKeyException conflict) {
            throw REQUEST_ID_CONFLICT.failure();
        }
        var record = new ListingStatusRecordEntity();
        record.setListingId(listingId);
        record.setFromStatus("ON_SALE");
        record.setToStatus("OFFLINE");
        record.setAction("DELIST");
        record.setOperatorUserId(actor);
        record.setRequestId(request.requestId());
        record.setReason(request.reason());
        history.insert(record);
        BigDecimal price = listing.getAskingPriceYuan();
        if (price == null && listing.getTotalPrice() != null) price = listing.getTotalPrice().movePointRight(4);
        jdbc.update("""
                INSERT INTO listing_delist_snapshot(delist_record_id,listing_id,listing_version,owner_customer_id,
                   title,address,layout,area,asking_price_yuan) VALUES (?,?,?,?,?,?,?,?,?)
                """, record.getId(), listingId, listing.getVersion(), listing.getOwnerCustomerId(),
                listing.getTitle(), listing.getAddress(), listing.getLayout(), listing.getArea(), price);
        listing.setStatus("OFFLINE");
        listing.setVersion(request.expectedVersion() + 1);
        outbox.publishLocked(listingId, listing);
        return new Receipt(listingId, request.requestId(), record.getId(), "OFFLINE", listing.getVersion());
    }

    private static void requireOwner(ListingEntity listing, String operation) {
        if (listing == null || !Integer.valueOf(0).equals(listing.getDeleted())) throw new RagException(RagErrorCode.NOT_FOUND);
        // Auth currently signs BROKER/STORE identities, not a Listing platform-wide resource scope.
        // Neither the compatibility businessAdmin bit nor a generic .all grant proves that scope.
        AuthzRequestScope.requireUserOrLegacyBrokerOwnership(listing.getOwnerUserId(), listing.getBrokerId(), operation, null);
    }

    /** Owner-only management read, independently authorized from the command. Never fabricate missing old facts. */
    @Transactional(readOnly = true)
    public SnapshotResult latestSnapshot(long listingId) {
        String operation = AuthzRequestScope.hasOperation("listing.read") ? "listing.read" : "listing.read.all";
        AuthzRequestScope.requireOperation(operation);
        var listing = listings.selectById(listingId);
        requireOwner(listing, operation);
        // Start with the latest real transition, not the latest available snapshot (which may be older).
        var rows = jdbc.query("""
                SELECT r.id,s.listing_version,s.owner_customer_id,s.title,s.address,s.layout,s.area,s.asking_price_yuan
                FROM listing_status_record r LEFT JOIN listing_delist_snapshot s
                  ON s.delist_record_id=r.id AND s.listing_id=r.listing_id
                WHERE r.listing_id=? AND r.from_status='ON_SALE' AND r.to_status='OFFLINE'
                ORDER BY r.id DESC LIMIT 1
                """, (rs, n) -> {
            Long version = rs.getObject("listing_version", Long.class);
            var facts = version == null ? null : new Facts(rs.getObject("owner_customer_id", Long.class),
                    rs.getString("title"), rs.getString("address"), rs.getString("layout"),
                    rs.getBigDecimal("area"), rs.getBigDecimal("asking_price_yuan"));
            return new SnapshotResult(facts != null && facts.complete() ? "AVAILABLE" : "HISTORY_INSUFFICIENT",
                    rs.getLong("id"), version, facts);
        }, listingId);
        if (!rows.isEmpty()) return rows.get(0);
        // An imported OFFLINE row with no transition evidence is not proof it was never on sale.
        boolean missing = "OFFLINE".equals(listing.getStatus()) && !Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM listing_status_record WHERE listing_id=?
                       AND from_status='PENDING_REVIEW' AND to_status='OFFLINE')
                   AND NOT EXISTS(SELECT 1 FROM listing_status_record WHERE listing_id=?
                       AND (to_status='ON_SALE' OR from_status='ON_SALE'))
                """, Boolean.class, listingId, listingId));
        return new SnapshotResult(missing ? "HISTORY_INSUFFICIENT" : "NO_DELIST_RECORDED", null, null, null);
    }

    public record Receipt(long listingId, String requestId, long delistRecordId, String status, long resultingVersion) { }
    public record SnapshotResult(String status, Long delistRecordId, Long listingVersion, Facts facts) { }
    public record Facts(Long ownerCustomerId, String title, String address, String layout, BigDecimal area,
                        BigDecimal askingPriceYuan) {
        boolean complete() {
            return ownerCustomerId != null && ownerCustomerId > 0 && title != null && !title.isBlank()
                    && address != null && !address.isBlank() && layout != null && !layout.isBlank()
                    && area != null && area.signum() > 0 && askingPriceYuan != null && askingPriceYuan.signum() > 0;
        }
    }
}
