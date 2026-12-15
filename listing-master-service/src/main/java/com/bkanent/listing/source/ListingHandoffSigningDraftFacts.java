package com.bkanent.listing.source;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.springframework.jdbc.core.JdbcTemplate;

/** Listing 域内的门店事实读取，不是授权、签收或交接办结入口。 */
final class ListingHandoffSigningDraftFacts {
    private static final int LIMIT = 64;
    private final JdbcTemplate jdbc;

    ListingHandoffSigningDraftFacts(JdbcTemplate jdbc) {
        this.jdbc = Objects.requireNonNull(jdbc);
    }

    Snapshot inspect(StoreScope scope) { return inspect(scope,0); }

    Snapshot inspect(StoreScope scope,long mapping) {
        if (scope == null || !scope.valid()) return incomplete();
        // 同一条一致性读先枚举原经办的候选，不能先按证据或门店过滤掉历史未知项。
        var rows = jdbc.query("""
                SELECT d.draft_id,d.listing_id,d.listing_version,d.broker_id,
                    o.company_id,o.attributed_store_org_id,o.attributed_store_business_id,o.business_date,
                    o.attributed_mapping_version,o.current_store_org_id,o.current_store_business_id,o.current_mapping_version,
                    CASE WHEN o.draft_id IS NOT NULL AND o.actor_user_id=d.actor_user_id
                        AND o.broker_id=d.broker_id AND o.listing_id=d.listing_id
                        AND o.listing_version=d.listing_version AND o.command_id=d.request_id THEN 1 ELSE 0 END AS proof,
                    CASE WHEN l.version=d.listing_version AND l.owner_user_id=d.actor_user_id AND l.broker_id=d.broker_id
                        AND l.deleted=0 AND l.status='ON_SALE' THEN 1 ELSE 0 END AS current_listing,
                    CASE WHEN r.signing_id IS NULL THEN 0 WHEN r.actor_user_id=d.actor_user_id THEN 1 ELSE 2 END AS registered,o.receipt_digest,o.operation_digest,o.ingress_body_hash
                FROM listing_signing_draft d
                LEFT JOIN listing_signing_draft_day_store_origin o ON o.draft_id=d.draft_id
                LEFT JOIN listing_info l ON l.id=d.listing_id
                LEFT JOIN listing_signing_registration r ON r.draft_id=d.draft_id
                WHERE d.actor_user_id=? AND (r.signing_id IS NULL OR r.actor_user_id<>d.actor_user_id)
                ORDER BY d.draft_id LIMIT 65
                """, (rs, index) -> new Candidate(rs.getLong(4), rs.getLong(5), rs.getLong(6), rs.getLong(7),
                rs.getBoolean(13), rs.getBoolean(14), rs.getInt(15),
                new Item(rs.getString(1), rs.getLong(2), rs.getLong(3), rs.getObject(8, LocalDate.class),
                        rs.getLong(9), rs.getLong(10), rs.getLong(11), rs.getLong(12),rs.getString(16),rs.getString(17),rs.getString(18))), scope.actorId());
        if (rows.size() > LIMIT) return incomplete();
        var items = new ArrayList<Item>();
        for (var row : rows) {
            if (!row.proven() || row.registered() != 0) return incomplete();
            // 只使用冻结的归属店；办理店与权限均不能用于推断历史归属或部门。
            if (row.companyId() != scope.companyId()) continue;
            if ((row.storeOrgId() == scope.storeOrgId()) != (row.storeBusinessId() == scope.storeBusinessId())) {
                return incomplete();
            }
            if (row.storeOrgId() != scope.storeOrgId()) continue;
            if (row.brokerId() != scope.brokerId() || !row.currentListing()) return incomplete();
            if (mapping>0 && (row.item().attributedMappingVersion()!=mapping || row.item().receiptDigest()==null
                    || !row.item().receiptDigest().matches("[a-f0-9]{64}"))) return incomplete();
            items.add(row.item());
        }
        return new Snapshot(false, List.copyOf(items));
    }

    private static Snapshot incomplete() {
        return new Snapshot(true, List.of());
    }

    record StoreScope(long companyId, long storeOrgId, long storeBusinessId, long actorId, long brokerId) {
        boolean valid() {
            return companyId > 0 && storeOrgId > 0 && storeBusinessId > 0 && actorId > 0 && brokerId > 0;
        }
    }

    record Snapshot(boolean blocked, List<Item> items) { }

    record Item(String draftId, long listingId, long listingVersion, LocalDate businessDate,
                long attributedMappingVersion, long currentStoreOrgId, long currentStoreBusinessId,
                long currentMappingVersion,String receiptDigest,String operationDigest,String requestDigest) { }

    private record Candidate(long brokerId, long companyId, long storeOrgId, long storeBusinessId,
                             boolean proven, boolean currentListing, int registered, Item item) { }
}
