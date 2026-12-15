package com.bkanent.listing.source;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import org.springframework.jdbc.core.JdbcTemplate;

/** 只读同门店退回材料；不能签收、换经办或当作原部门。 */
final class ListingHandoffReturnedSigningFacts {
    private static final int LIMIT = 64;
    private final JdbcTemplate jdbc;

    ListingHandoffReturnedSigningFacts(JdbcTemplate jdbc) {
        this.jdbc = Objects.requireNonNull(jdbc);
    }

    Snapshot inspect(ListingHandoffSigningDraftFacts.StoreScope scope) { return inspect(scope,0); }

    Snapshot inspect(ListingHandoffSigningDraftFacts.StoreScope scope,long mapping) {
        if (scope == null || !scope.valid()) return incomplete();
        // 先枚举本人的现行未结，再按来源归类，不能先把未知候选过滤为零。
        var rows = jdbc.query("""
                WITH sources AS (
                    SELECT signing_id,1 AS rev,NULL AS event_id,hold_id,listing_id,listing_version,actor_user_id,
                           broker_id,company_id,business_date,attributed_store_org_id,attributed_store_business_id,attributed_mapping_version,
                           current_store_org_id,current_store_business_id,command_id,declaration_digest AS digest,
                           NULL AS collaboration_id,NULL AS proposal_id,NULL AS proposal_version,
                           NULL AS proposal_digest,draft_id,1 AS mode
                    FROM listing_signing_single_submission_day_store_origin WHERE actor_user_id=?
                    UNION ALL
                    SELECT signing_id,1,NULL,hold_id,listing_id,listing_version,actor_user_id,broker_id,company_id,
                           business_date,attributed_store_org_id,attributed_store_business_id,attributed_mapping_version,current_store_org_id,
                           current_store_business_id,command_id,declaration_digest,collaboration_id,NULL,
                           collaboration_version,NULL,draft_id,2
                    FROM listing_signing_collab_registration_day_store_origin WHERE actor_user_id=?
                    UNION ALL
                    SELECT signing_id,revision_after,event_id,hold_id,listing_id,listing_version,actor_user_id,broker_id,
                           company_id,business_date,attributed_store_org_id,attributed_store_business_id,attributed_mapping_version,current_store_org_id,
                           current_store_business_id,command_id,revision_digest,NULL,NULL,NULL,NULL,NULL,3
                    FROM listing_signing_single_resubmission_day_store_origin WHERE actor_user_id=?
                    UNION ALL
                    SELECT signing_id,revision_after,event_id,hold_id,listing_id,listing_version,actor_user_id,broker_id,
                           company_id,business_date,attributed_store_org_id,attributed_store_business_id,attributed_mapping_version,current_store_org_id,
                           current_store_business_id,command_id,revision_digest,collaboration_id,proposal_id,
                           proposal_version,proposal_digest,NULL,4
                    FROM listing_signing_collab_resubmission_day_store_origin WHERE actor_user_id=?
                )
                SELECT r.signing_id,d.listing_id,q.event_id AS return_id,r.registration_revision,
                       r.registration_revision-1 AS material_revision,o.listing_version,o.digest,o.broker_id,o.company_id,
                       o.business_date,o.attributed_store_org_id,o.attributed_store_business_id,
                       o.current_store_org_id,o.current_store_business_id,o.attributed_mapping_version,q.request_hash AS return_hash,h.hold_id,
                       CASE WHEN o.mode IN (1,2) THEN r.request_hash ELSE n.request_hash END AS material_hash,
                       CASE WHEN r.registered_company_id=o.company_id AND o.actor_user_id=r.actor_user_id
                            AND d.actor_user_id=r.actor_user_id AND d.broker_id=o.broker_id AND d.listing_id=o.listing_id
                            AND l.id=o.listing_id AND l.owner_user_id=o.actor_user_id AND l.broker_id=o.broker_id
                            AND l.owner_customer_id=d.seller_profile_id AND l.status='ON_SALE' AND l.deleted=0
                            AND l.version=o.listing_version AND r.initial_hold_id=o.hold_id
                            AND h.hold_id IS NOT NULL AND q.event_id IS NOT NULL AND q.request_hash IS NOT NULL
                            AND q.recorded_ms>=r.registered_ms
                    AND NOT EXISTS (SELECT 1 FROM listing_signing_approval a WHERE a.signing_id=r.signing_id)
                    AND NOT EXISTS (SELECT 1 FROM listing_signing_cancellation x WHERE x.signing_id=r.signing_id)
                    AND NOT EXISTS (SELECT 1 FROM listing_transfer_termination x WHERE x.signing_id=r.signing_id)
                    AND NOT EXISTS (SELECT 1 FROM listing_signing_revision newer
                        WHERE newer.signing_id=r.signing_id AND newer.revision_after>r.registration_revision)
                            AND (
                              (o.mode IN (1,2) AND o.draft_id=r.draft_id AND o.listing_version=d.listing_version
                                AND o.command_id=r.request_id)
                              OR
                              (o.mode IN (3,4) AND n.action='RESUBMIT' AND n.actor_user_id=r.actor_user_id
                                AND n.listing_version=o.listing_version AND n.event_id=o.event_id
                                AND o.command_id=n.request_id
                                AND n.recorded_ms>=r.registered_ms AND n.recorded_ms<=q.recorded_ms)
                            )
                            AND (
                              (o.mode IN (1,3) AND c.collaboration_id IS NULL)
                              OR
                              (o.mode IN (2,4) AND i.collaboration_id IS NOT NULL AND i.listing_version=o.listing_version
                                AND i.company_id=o.company_id AND i.seller_user_id=o.actor_user_id
                                AND i.seller_broker_id=o.broker_id AND i.seller_user_id<>i.buyer_user_id
                                AND (
                                  (o.mode=2 AND c.collaboration_version=o.proposal_version
                                    AND ib.buyer_user_id=i.buyer_user_id AND isel.seller_user_id=i.seller_user_id)
                                  OR
                                  (o.mode=4 AND p.proposal_id IS NOT NULL AND pb.snapshot_hash=o.proposal_digest
                                    AND ps.snapshot_hash=o.proposal_digest AND pb.actor_user_id=i.buyer_user_id
                                    AND ps.actor_user_id=i.seller_user_id)
                                ))
                            ) THEN 1 ELSE 0 END AS proven
                FROM listing_signing_registration r
                LEFT JOIN listing_signing_draft d ON d.draft_id=r.draft_id
                LEFT JOIN listing_info l ON l.id=d.listing_id
                LEFT JOIN listing_signing_primary_hold h ON h.listing_id=d.listing_id AND h.signing_id=r.signing_id AND h.hold_id=r.initial_hold_id
                LEFT JOIN listing_signing_revision q ON q.signing_id=r.signing_id AND q.listing_id=d.listing_id
                    AND q.hold_id=r.initial_hold_id AND q.revision_after=r.registration_revision AND q.action='RETURN'
                    AND q.actor_user_id<>r.actor_user_id
                LEFT JOIN listing_signing_revision n ON n.signing_id=r.signing_id AND n.listing_id=d.listing_id
                    AND n.hold_id=r.initial_hold_id AND n.revision_after=r.registration_revision-1
                LEFT JOIN sources o ON o.signing_id=r.signing_id AND o.rev=r.registration_revision-1
                LEFT JOIN listing_signing_collaboration_registration c ON c.signing_id=r.signing_id
                LEFT JOIN listing_signing_collaboration i ON i.collaboration_id=c.collaboration_id AND i.collaboration_id=o.collaboration_id AND i.listing_id=d.listing_id
                LEFT JOIN listing_signing_buyer_confirmation ib ON ib.collaboration_id=c.collaboration_id AND ib.collaboration_version=c.collaboration_version
                LEFT JOIN listing_signing_seller_confirmation isel ON isel.collaboration_id=c.collaboration_id AND isel.collaboration_version=c.collaboration_version
                LEFT JOIN listing_signing_collaboration_correction p ON p.proposal_id=o.proposal_id AND p.signing_id=r.signing_id
                    AND p.proposal_version=o.proposal_version AND p.base_registration_revision=o.rev-1 AND p.hold_id=o.hold_id
                LEFT JOIN listing_signing_collaboration_correction_confirm pb ON pb.proposal_id=p.proposal_id AND pb.side='BUYER'
                LEFT JOIN listing_signing_collaboration_correction_confirm ps ON ps.proposal_id=p.proposal_id AND ps.side='SELLER'
                WHERE r.actor_user_id=? AND r.status='CORRECTION_REQUIRED'
                ORDER BY r.signing_id LIMIT 65
                """, (rs, index) -> new Candidate(rs.getBoolean("proven") && Objects.equals(rs.getString("digest"), hex(rs.getBytes("material_hash"))), rs.getLong("broker_id"), rs.getLong("company_id"),
                rs.getLong("attributed_store_org_id"), rs.getLong("attributed_store_business_id"),
                rs.getLong("current_store_org_id"), rs.getLong("current_store_business_id"),rs.getLong("attributed_mapping_version"),
                new Item(rs.getString("signing_id"), rs.getLong("listing_id"), rs.getString("return_id"),
                        rs.getLong("registration_revision"), rs.getLong("material_revision"), rs.getLong("listing_version"),
                        rs.getString("digest"), rs.getObject("business_date", LocalDate.class),hex(rs.getBytes("return_hash")),rs.getString("hold_id"))), scope.actorId(), scope.actorId(), scope.actorId(), scope.actorId(), scope.actorId());
        if (rows.size() > LIMIT) return incomplete();
        var items = new ArrayList<Item>();
        var seen = new java.util.HashSet<String>();
        for (var row : rows) {
            var item = row.item();
            if (!row.proven() || row.company() <= 0 || row.storeOrg() <= 0 || row.store() <= 0
                    || row.currentOrg() <= 0 || row.currentStore() <= 0 || item.businessDate() == null
                    || item.digest() == null || !item.digest().matches("[a-f0-9]{64}")
                    || !seen.add(item.signingId())) return incomplete();
            if (row.company() != scope.companyId()) continue;
            if ((row.storeOrg() == scope.storeOrgId()) != (row.store() == scope.storeBusinessId())) return incomplete();
            if (row.storeOrg() != scope.storeOrgId()) continue;
            if (row.broker() != scope.brokerId() || (mapping>0 && (row.mapping()!=mapping || item.returnDigest()==null))) return incomplete();
            items.add(item);
        }
        return new Snapshot(false, List.copyOf(items));
    }

    private static String hex(byte[] hash) { return hash == null || hash.length != 32 ? null : HexFormat.of().formatHex(hash); }

    private static Snapshot incomplete() { return new Snapshot(true, List.of()); }

    record Snapshot(boolean blocked, List<Item> items) { }
    record Item(String signingId, long listingId, String returnId, long returnRevision, long materialRevision,
                long listingVersion, String digest, LocalDate businessDate,String returnDigest,String holdId) { }

    private record Candidate(boolean proven, long broker, long company, long storeOrg, long store,
                             long currentOrg, long currentStore,long mapping, Item item) { }
}
