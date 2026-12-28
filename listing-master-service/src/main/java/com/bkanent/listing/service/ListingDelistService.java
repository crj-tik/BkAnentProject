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
import com.bkanent.listing.model.ListingRelistPrecheckResponse;
import com.bkanent.listing.rag.ListingRagOutbox;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;
import java.util.function.BiConsumer;

import static com.bkanent.listing.service.ListingDelistConflict.*;

/** LR-198: each real delisting captures independent facts; the responsible user's draft stays in place. */
@Service
public class ListingDelistService {
    private static final String OPERATION = "listing.delist";
    private static final Pattern REQUEST_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}");

    private final JdbcTemplate jdbc;
    private final ListingMapper listings;
    private final ListingStatusRecordMapper history;
    private final ListingCommandReceiptService receipts;
    private final ListingRagOutbox outbox;
    private final ListingDelistAuthorization authorization;

    private ListingHrAppointmentParentFence hrParentFence;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void bindHrParentFence(ListingHrAppointmentParentFence gate){hrParentFence=gate;}

    public ListingDelistService(JdbcTemplate jdbc, ListingMapper listings, ListingStatusRecordMapper history,
                                ListingCommandReceiptService receipts, ListingRagOutbox outbox,
                                ListingDelistAuthorization authorization) {
        this.jdbc = jdbc;
        this.listings = listings;
        this.history = history;
        this.receipts = receipts;
        this.outbox = outbox;
        this.authorization = authorization;
    }

    @Transactional(rollbackFor = Exception.class)
    public Receipt delist(long listingId, ListingDelistRequest request) {
        if (listingId <= 0) throw new RagException(RagErrorCode.INVALID_ARGUMENT, "listingId");
        authorization.requireCandidate(listingId);
        if (request == null || request.requestId() == null || !REQUEST_ID.matcher(request.requestId()).matches()) {
            throw new RagException(RagErrorCode.INVALID_ARGUMENT, "requestId");
        }
        if (request.expectedVersion() == null || request.expectedVersion() < 0 || request.expectedVersion() == Long.MAX_VALUE) {
            throw new RagException(RagErrorCode.INVALID_ARGUMENT, "expectedVersion");
        }
        if (request.reason() != null && (request.reason().isBlank() || request.reason().length() > 255)) {
            throw new RagException(RagErrorCode.INVALID_ARGUMENT, "reason");
        }
        // Same lock order as every other managed writer and the index backfill.
        outbox.lock(listingId);
        var listing = listings.selectOne(new LambdaQueryWrapper<ListingEntity>()
                .eq(ListingEntity::getId, listingId).last("FOR UPDATE"));
        requireDelistAccess(listingId, listing);
        long actor = AuthzRequestScope.actorId();
        byte[] hash = receipts.requestHash(List.of(listingId, request));
        var prior = receipts.find(actor, OPERATION, request.requestId());
        if (prior.isPresent()) {
            if (!Arrays.equals(prior.get().requestHash(), hash) || !Long.valueOf(listingId).equals(prior.get().listingId())) {
                throw REQUEST_ID_CONFLICT.failure();
            }
            // Never return the current draft or the most recent cycle for a historical retry.
            Receipt original = jdbc.queryForObject("""
                    SELECT r.id,s.listing_version FROM listing_status_record r JOIN listing_delist_snapshot s
                      ON s.delist_record_id=r.id AND s.listing_id=r.listing_id
                    WHERE r.listing_id=? AND r.operator_user_id=? AND r.request_id=?
                      AND r.from_status='ON_SALE' AND r.to_status='OFFLINE'
                    """, (rs, n) -> new Receipt(listingId, request.requestId(), rs.getLong(1),
                    "OFFLINE", rs.getLong(2) + 1), listingId, actor, request.requestId());
            requireDelistAccess(listingId, listing);
            return original;
        }
        if (!request.expectedVersion().equals(listing.getVersion())) throw LISTING_VERSION_CONFLICT.failure();
        if (!"ON_SALE".equals(listing.getStatus())) throw LISTING_NOT_ON_SALE.failure();
        if(hrParentFence!=null)hrParentFence.requireUnreserved(listingId);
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
        if (history.insert(record) != 1 || record.getId() == null) {
            throw new IllegalStateException("Missing listing delist status record");
        }
        BigDecimal price = askingPriceYuan(listing.getAskingPriceYuan(), listing.getTotalPrice());
        jdbc.update("""
                INSERT INTO listing_delist_snapshot(delist_record_id,listing_id,listing_version,owner_customer_id,
                   title,address,layout,area,asking_price_yuan) VALUES (?,?,?,?,?,?,?,?,?)
                """, record.getId(), listingId, listing.getVersion(), listing.getOwnerCustomerId(),
                listing.getTitle(), listing.getAddress(), listing.getLayout(), listing.getArea(), price);
        listing.setStatus("OFFLINE");
        listing.setVersion(request.expectedVersion() + 1);
        outbox.publishLocked(listingId, listing);
        requireDelistAccess(listingId, listing);
        return new Receipt(listingId, request.requestId(), record.getId(), "OFFLINE", listing.getVersion());
    }

    @Transactional(readOnly = true)
    public DelistPreflight preflight(long listingId) {
        if (listingId <= 0) throw new RagException(RagErrorCode.INVALID_ARGUMENT, "listingId");
        authorization.requireCandidate(listingId);
        return jdbc.query("""
                SELECT owner_user_id,broker_id,status,version FROM listing_info WHERE id=? AND deleted=0
                """, rs -> {
            if (!rs.next()) throw new RagException(RagErrorCode.NOT_FOUND);
            authorization.require(listingId, rs.getObject("owner_user_id", Long.class), rs.getObject("broker_id", Long.class));
            String status = rs.getString("status");
            Long version = rs.getObject("version", Long.class);
            return new DelistPreflight(Long.toString(listingId), status, version == null ? null : version.toString(),
                    "ON_SALE".equals(status) && version != null && version >= 0 && version < Long.MAX_VALUE);
        }, listingId);
    }

    private void requireDelistAccess(long listingId, ListingEntity listing) {
        if (listing == null || !Integer.valueOf(0).equals(listing.getDeleted())) throw new RagException(RagErrorCode.NOT_FOUND);
        authorization.require(listingId, listing.getOwnerUserId(), listing.getBrokerId());
    }

    private static void requireOwner(Long ownerUserId, Long brokerId, String operation) {
        // Neither the compatibility businessAdmin bit nor a generic .all grant proves a resource scope.
        AuthzRequestScope.requireUserOrLegacyBrokerOwnership(ownerUserId, brokerId, operation, null);
    }

    /** Owner-only management read, independently authorized from the command. Never fabricate missing old facts. */
    @Transactional(readOnly = true)
    public SnapshotResult latestSnapshot(long listingId) {
        return readOwnedDraft(listingId).snapshot();
    }

    @Transactional(readOnly = true)
    public ListingRelistPrecheckResponse relistPrecheck(long listingId) {
        var current=readOwnedDraft(listingId).precheck(listingId);
        if(!hasPhysicalIdentity(jdbc,listingId)) {
            var issues=new java.util.ArrayList<>(current.issues());
            issues.add(new ListingRelistPrecheckResponse.Issue("physicalIdentity","PHYSICAL_IDENTITY_REQUIRED"));
            return new ListingRelistPrecheckResponse(current.listingId(),current.listingStatus(),current.listingVersion(),
                current.delistRecordId(),current.snapshotVersion(),current.result(),current.differences(),issues);
        }
        return current;
    }

    static boolean hasPhysicalIdentity(JdbcTemplate jdbc,long id) {
        // 真实固定结构必须与存储的唯一标识相符；仅有旧自由地址/普通状态不等于物理房源。
        var rows=jdbc.query("""
            SELECT district_code,project_name,project_address,building_no,unit_no,room_no,physical_identity_key,physical_address_guard_key
            FROM listing_info WHERE id=? AND deleted=0 AND physical_identity_key IS NOT NULL
            """,(r,n)->{
                try {
                    var physical=new com.bkanent.listing.model.ListingPhysicalAddress(r.getString(1),r.getString(2),r.getString(3),r.getString(4),r.getString(5),r.getString(6));
                    return physical.key().equals(r.getString(7))&&physical.addressGuardKey().equals(r.getString(8));
                } catch(com.bkanent.common.rag.RagException invalid) {return false;}
            },id);
        return rows.size()==1&&rows.get(0);
    }

    static String managementReadOperation() {
        return AuthzRequestScope.hasOperation("listing.read") ? "listing.read" : "listing.read.all";
    }

    /** Check ownership before touching history; recheck it in the same read view as the returned facts. */
    private ManagedDraft readOwnedDraft(long listingId) {
        String operation = managementReadOperation();
        requireOwnedListing(listingId, operation, false);
        return readDraftFacts(listingId, operation);
    }

    /** For commands, lock the actual listing row after the outbox identity and before any ordinary SELECT. */
    void requireOwnedListing(long listingId, String operation, boolean forUpdate) {
        AuthzRequestScope.requireOperation(operation);
        String sql = "SELECT owner_user_id,broker_id FROM listing_info WHERE id=? AND deleted=0";
        jdbc.query(forUpdate ? sql + " FOR UPDATE" : sql, rs -> {
            if (!rs.next()) throw new RagException(RagErrorCode.NOT_FOUND);
            requireOwner(rs.getObject("owner_user_id", Long.class), rs.getObject("broker_id", Long.class), operation);
            return null;
        }, listingId);
    }

    ManagedDraft readDraftFacts(long listingId, String operation) {
        return readDraftFacts(listingId, (owner, broker) -> requireOwner(owner, broker, operation));
    }

    ManagedDraft readDraftFacts(long listingId, BiConsumer<Long, Long> authorize) {
        var rows = jdbc.query("""
                SELECT l.owner_user_id,l.broker_id,l.status,l.version,l.owner_customer_id,l.title,l.address,l.layout,
                       l.area,l.asking_price_yuan,l.total_price,r.id AS delist_id,s.listing_version AS snapshot_version,
                       s.owner_customer_id AS old_owner,s.title AS old_title,s.address AS old_address,
                       s.layout AS old_layout,s.area AS old_area,s.asking_price_yuan AS old_price,
                       b.owner_customer_id AS bound_owner,b.resulting_version AS binding_version,
                       (SELECT MAX(h.id) FROM listing_status_record h WHERE h.listing_id=l.id
                          AND (h.from_status='ON_SALE' OR h.to_status='ON_SALE' OR h.action='TRANSFER_VOID_OFFLINE')) AS last_sale_id,
                       EXISTS(SELECT 1 FROM listing_status_record h WHERE h.listing_id=l.id
                          AND h.from_status='PENDING_REVIEW' AND h.to_status='OFFLINE') AS pending_to_offline
                FROM listing_info l
                LEFT JOIN listing_status_record r ON r.id=(SELECT MAX(h.id) FROM listing_status_record h
                          WHERE h.listing_id=l.id AND (h.from_status='ON_SALE' OR h.action='TRANSFER_VOID_OFFLINE') AND h.to_status='OFFLINE')
                LEFT JOIN listing_delist_snapshot s ON s.delist_record_id=r.id AND s.listing_id=l.id
                LEFT JOIN listing_owner_binding_change b ON b.id=(SELECT c.id FROM listing_owner_binding_change c
                          WHERE c.listing_id=l.id AND c.delist_record_id=r.id
                          ORDER BY c.resulting_version DESC LIMIT 1)
                WHERE l.id=? AND l.deleted=0
                """, (rs, n) -> {
            Long owner = rs.getObject("owner_user_id", Long.class);
            Long broker = rs.getObject("broker_id", Long.class);
            authorize.accept(owner, broker);
            String status = rs.getString("status");
            Long lastSaleId = rs.getObject("last_sale_id", Long.class);
            Long delistId = rs.getObject("delist_id", Long.class);
            Long snapshotVersion = rs.getObject("snapshot_version", Long.class);
            var before = snapshotVersion == null ? null : new Facts(rs.getObject("old_owner", Long.class),
                    rs.getString("old_title"), rs.getString("old_address"), rs.getString("old_layout"),
                    rs.getBigDecimal("old_area"), rs.getBigDecimal("old_price"));
            // Anchor on the transition, even if its snapshot is missing; never select an older complete snapshot.
            String historyStatus;
            if (delistId != null) {
                historyStatus = before != null && before.complete() ? "AVAILABLE" : "HISTORY_INSUFFICIENT";
            } else {
                boolean firstOffline = rs.getBoolean("pending_to_offline") && lastSaleId == null;
                historyStatus = "OFFLINE".equals(status) && !firstOffline ? "HISTORY_INSUFFICIENT" : "NO_DELIST_RECORDED";
            }
            var snapshot = new SnapshotResult(historyStatus, delistId, snapshotVersion, before);
            var draft = new Facts(rs.getObject("owner_customer_id", Long.class), rs.getString("title"),
                    rs.getString("address"), rs.getString("layout"), rs.getBigDecimal("area"),
                    askingPriceYuan(rs.getBigDecimal("asking_price_yuan"), rs.getBigDecimal("total_price")));
            return new ManagedDraft(owner, broker, status, rs.getObject("version", Long.class), draft, snapshot, lastSaleId,
                    rs.getObject("bound_owner", Long.class), rs.getObject("binding_version", Long.class));
        }, listingId);
        if (rows.isEmpty()) throw new RagException(RagErrorCode.NOT_FOUND);
        return rows.get(0);
    }

    private static BigDecimal askingPriceYuan(BigDecimal yuan, BigDecimal legacyWan) {
        return yuan != null || legacyWan == null ? yuan : legacyWan.movePointRight(4);
    }

    record ManagedDraft(Long ownerUserId, Long brokerId, String status, Long version, Facts draft,
                        SnapshotResult snapshot, Long lastSaleRecordId, Long boundOwner, Long bindingVersion) {
        // 只有当前真实下架流水能成为新的送审锚点；没有旧流水时不从草稿补造。
        Long currentDelistRecordId() {
            return "OFFLINE".equals(status) && lastSaleRecordId != null
                    && lastSaleRecordId.equals(snapshot.delistRecordId()) ? snapshot.delistRecordId() : null;
        }

        boolean relistCycleAvailable() {
            Long baseline = snapshot.listingVersion();
            return "OFFLINE".equals(status) && lastSaleRecordId != null && lastSaleRecordId.equals(snapshot.delistRecordId())
                    && "AVAILABLE".equals(snapshot.status()) && baseline != null && baseline >= 0
                    && version != null && version > baseline;
        }

        boolean currentOwnerBindingVerified() {
            return relistCycleAvailable() && boundOwner != null && boundOwner > 0
                    && boundOwner.equals(draft.ownerCustomerId()) && bindingVersion != null
                    && bindingVersion <= version && bindingVersion - snapshot.listingVersion() > 1;
        }

        ListingRelistPrecheckResponse precheck(long listingId) {
            return ListingRelistComparison.evaluate(listingId, this);
        }
    }

    public record Receipt(long listingId, String requestId, long delistRecordId, String status, long resultingVersion) { }
    public record DelistPreflight(String listingId, String listingStatus, String listingVersion, boolean canDelist) { }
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
