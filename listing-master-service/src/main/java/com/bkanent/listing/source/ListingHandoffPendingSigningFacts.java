package com.bkanent.listing.source;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import org.springframework.jdbc.core.JdbcTemplate;

/** 原经办待独立专项审核的签约登记，不是退回待补正项，也不赋予审批或接手权限。 */
final class ListingHandoffPendingSigningFacts {
    private static final int LIMIT=64;
    private final JdbcTemplate jdbc;

    ListingHandoffPendingSigningFacts(JdbcTemplate jdbc) { this.jdbc=Objects.requireNonNull(jdbc); }

    Snapshot inspect(ListingHandoffSigningDraftFacts.StoreScope scope) {
        return inspect(scope,0);
    }

    Snapshot inspect(ListingHandoffSigningDraftFacts.StoreScope scope,long requiredMapping) {
        if (scope==null || !scope.valid()) return blocked();
        // 先纳入原经办的全部待审登记，外联准确当前版本；不能先按门店过滤旧缺源。
        var rows=jdbc.query("""
                WITH origin AS (
                    SELECT signing_id,1 AS revision_after,NULL AS event_id,hold_id,listing_id,listing_version,draft_id,
                           NULL AS collaboration_id,NULL AS proposal_id,NULL AS proposal_version,NULL AS proposal_digest,
                           NULL AS return_id,NULL AS return_revision,NULL AS return_digest,NULL AS prior_revision,NULL AS prior_listing_version,NULL AS prior_digest,
                           actor_user_id,broker_id,company_id,business_date,attributed_store_org_id,attributed_store_business_id,
                           attributed_mapping_version,current_store_org_id,current_store_business_id,
                           command_id,declaration_digest AS digest,1 AS mode
                    FROM listing_signing_single_submission_day_store_origin WHERE actor_user_id=?
                    UNION ALL
                    SELECT signing_id,1,NULL,hold_id,listing_id,listing_version,draft_id,collaboration_id,NULL,collaboration_version,NULL,
                           NULL,NULL,NULL,NULL,NULL,NULL,actor_user_id,broker_id,company_id,business_date,attributed_store_org_id,
                           attributed_store_business_id,attributed_mapping_version,current_store_org_id,current_store_business_id,
                           command_id,declaration_digest,2
                    FROM listing_signing_collab_registration_day_store_origin WHERE actor_user_id=?
                    UNION ALL
                    SELECT signing_id,revision_after,event_id,hold_id,listing_id,listing_version,NULL,NULL,NULL,NULL,NULL,
                           return_id,return_revision,return_digest,prior_revision,prior_listing_version,prior_digest,actor_user_id,
                           broker_id,company_id,business_date,attributed_store_org_id,attributed_store_business_id,
                           attributed_mapping_version,current_store_org_id,current_store_business_id,command_id,revision_digest,3
                    FROM listing_signing_single_resubmission_day_store_origin WHERE actor_user_id=?
                    UNION ALL
                    SELECT signing_id,revision_after,event_id,hold_id,listing_id,listing_version,NULL,collaboration_id,proposal_id,
                           proposal_version,proposal_digest,return_id,return_revision,return_digest,prior_revision,prior_listing_version,prior_digest,
                           actor_user_id,broker_id,company_id,business_date,attributed_store_org_id,attributed_store_business_id,
                           attributed_mapping_version,current_store_org_id,current_store_business_id,command_id,revision_digest,4
                    FROM listing_signing_collab_resubmission_day_store_origin WHERE actor_user_id=?
                )
                SELECT r.signing_id,r.status,d.listing_id,h.hold_id,r.registration_revision,o.listing_version,
                    o.broker_id,o.company_id,o.attributed_store_org_id,o.attributed_store_business_id,o.attributed_mapping_version,
                    o.current_store_org_id,o.current_store_business_id,o.business_date,o.digest,o.mode,o.return_digest,o.prior_digest,
                    CASE WHEN o.mode IN (1,2) THEN r.request_hash ELSE x.request_hash END AS actual_digest,
                    q.request_hash AS actual_return,
                    CASE WHEN o.prior_revision=1 THEN r.request_hash ELSE previous.request_hash END AS actual_prior,
                    CASE WHEN r.registered_company_id=o.company_id AND r.actor_user_id=o.actor_user_id
                          AND d.actor_user_id=r.actor_user_id AND d.broker_id=o.broker_id AND d.listing_id=o.listing_id
                          AND l.id=o.listing_id AND l.owner_user_id=r.actor_user_id AND l.broker_id=o.broker_id AND l.deleted=0
                          AND l.owner_customer_id=d.seller_profile_id AND l.status='ON_SALE' AND l.version=o.listing_version
                          AND h.hold_id=o.hold_id AND h.held_ms=r.registered_ms
                          AND (
                              (o.mode IN (1,2) AND r.registration_revision=1 AND o.draft_id=d.draft_id
                                  AND o.listing_version=d.listing_version AND o.command_id=r.request_id)
                              OR (o.mode IN (3,4) AND x.event_id=o.event_id AND x.request_id=o.command_id
                                  AND x.listing_version=o.listing_version AND x.recorded_ms>=q.recorded_ms
                                  AND q.event_id=o.return_id AND q.revision_after=x.revision_after-1 AND q.recorded_ms>=r.registered_ms
                                  AND o.prior_revision=q.revision_after-1
                                  AND ((o.prior_revision=1 AND d.listing_version=o.prior_listing_version)
                                    OR (previous.event_id IS NOT NULL AND previous.listing_version=o.prior_listing_version
                                      AND previous.recorded_ms>=r.registered_ms AND previous.recorded_ms<=q.recorded_ms)))
                          )
                          AND (
                              (o.mode IN (1,3) AND link.collaboration_id IS NULL)
                              OR ((o.mode IN (2,4)) AND i.collaboration_id=link.collaboration_id AND i.company_id=o.company_id
                                  AND i.seller_user_id=r.actor_user_id AND i.seller_broker_id=o.broker_id AND i.buyer_user_id<>r.actor_user_id
                                  AND ((o.mode=2 AND i.listing_version=o.listing_version AND link.collaboration_version=o.proposal_version
                                      AND ib.buyer_user_id=i.buyer_user_id AND isel.seller_user_id=i.seller_user_id
                                      AND ib.buyer_profile_id=d.buyer_profile_id AND isel.seller_profile_id=d.seller_profile_id
                                      AND ib.buyer_attestation_id=r.buyer_attestation_id AND isel.seller_attestation_id=r.seller_attestation_id
                                      AND ib.buyer_identity_revision=r.buyer_identity_revision AND isel.seller_identity_revision=r.seller_identity_revision
                                      AND ib.confirmed_ms<=r.registered_ms AND isel.confirmed_ms<=r.registered_ms)
                                    OR (o.mode=4 AND p.proposal_id IS NOT NULL AND pb.snapshot_hash=o.proposal_digest
                                      AND ps.snapshot_hash=o.proposal_digest AND pb.actor_user_id=i.buyer_user_id
                                      AND ps.actor_user_id=i.seller_user_id AND pb.profile_id=d.buyer_profile_id
                                      AND ps.profile_id=d.seller_profile_id AND pb.confirmed_ms>=p.proposed_ms AND ps.confirmed_ms>=p.proposed_ms
                                      AND pb.confirmed_ms<=x.recorded_ms AND ps.confirmed_ms<=x.recorded_ms)))
                          )
                          AND NOT EXISTS (SELECT 1 FROM listing_signing_revision newer WHERE newer.signing_id=r.signing_id
                                          AND (newer.revision_after>r.registration_revision
                                               OR (o.mode IN (1,2) AND newer.revision_after>=1)))
                          AND NOT EXISTS (SELECT 1 FROM listing_signing_approval a WHERE a.signing_id=r.signing_id)
                          AND NOT EXISTS (SELECT 1 FROM listing_signing_cancellation c WHERE c.signing_id=r.signing_id)
                          AND NOT EXISTS (SELECT 1 FROM listing_transfer_termination t WHERE t.signing_id=r.signing_id)
                    THEN 1 ELSE 0 END AS proven
                FROM listing_signing_registration r
                LEFT JOIN listing_signing_draft d ON d.draft_id=r.draft_id
                LEFT JOIN listing_info l ON l.id=d.listing_id
                LEFT JOIN listing_signing_primary_hold h ON h.signing_id=r.signing_id AND h.listing_id=d.listing_id AND h.hold_id=r.initial_hold_id
                LEFT JOIN origin o ON o.signing_id=r.signing_id AND o.revision_after=r.registration_revision
                LEFT JOIN listing_signing_revision x ON x.signing_id=r.signing_id AND x.listing_id=d.listing_id
                    AND x.hold_id=r.initial_hold_id AND x.revision_after=r.registration_revision AND x.action='RESUBMIT' AND x.actor_user_id=r.actor_user_id
                LEFT JOIN listing_signing_revision q ON q.signing_id=r.signing_id AND q.listing_id=d.listing_id AND q.hold_id=r.initial_hold_id
                    AND q.revision_after=o.return_revision AND q.action='RETURN' AND q.actor_user_id<>r.actor_user_id
                LEFT JOIN listing_signing_revision previous ON previous.signing_id=r.signing_id AND previous.listing_id=d.listing_id
                    AND previous.hold_id=r.initial_hold_id AND previous.revision_after=o.prior_revision AND previous.action='RESUBMIT'
                    AND previous.actor_user_id=r.actor_user_id
                LEFT JOIN listing_signing_collaboration_registration link ON link.signing_id=r.signing_id
                LEFT JOIN listing_signing_collaboration i ON i.collaboration_id=link.collaboration_id AND i.collaboration_id=o.collaboration_id
                    AND i.listing_id=d.listing_id
                LEFT JOIN listing_signing_buyer_confirmation ib ON ib.collaboration_id=link.collaboration_id AND ib.collaboration_version=link.collaboration_version
                LEFT JOIN listing_signing_seller_confirmation isel ON isel.collaboration_id=link.collaboration_id AND isel.collaboration_version=link.collaboration_version
                LEFT JOIN listing_signing_collaboration_correction p ON p.proposal_id=o.proposal_id AND p.signing_id=r.signing_id
                    AND p.proposal_version=o.proposal_version AND p.base_registration_revision=o.return_revision AND p.hold_id=o.hold_id
                    AND p.return_event_id=o.return_id AND p.actor_user_id=r.actor_user_id
                LEFT JOIN listing_signing_collaboration_correction_confirm pb ON pb.proposal_id=p.proposal_id AND pb.side='BUYER'
                LEFT JOIN listing_signing_collaboration_correction_confirm ps ON ps.proposal_id=p.proposal_id AND ps.side='SELLER'
                WHERE r.actor_user_id=? AND r.status='PENDING_REVIEW'
                ORDER BY r.signing_id LIMIT 65
                """,(r,n)->{
            var item=new Item(r.getString("signing_id"),r.getLong("listing_id"),r.getString("hold_id"),
                    r.getLong("registration_revision"),r.getLong("listing_version"),r.getString("digest"),
                    r.getObject("business_date",LocalDate.class));
            int mode=r.getInt("mode");
            boolean proven=r.getBoolean("proven") && "PENDING_REVIEW".equals(r.getString("status"))
                    && exact(item.materialDigest(),r.getBytes("actual_digest"))
                    && (mode==1 || mode==2 || ((mode==3 || mode==4)
                       && exact(r.getString("return_digest"),r.getBytes("actual_return"))
                       && exact(r.getString("prior_digest"),r.getBytes("actual_prior"))));
            return new Candidate(proven,r.getLong("broker_id"),r.getLong("company_id"),r.getLong("attributed_store_org_id"),
                    r.getLong("attributed_store_business_id"),r.getLong("attributed_mapping_version"),r.getLong("current_store_org_id"),
                    r.getLong("current_store_business_id"),item);
        },scope.actorId(),scope.actorId(),scope.actorId(),scope.actorId(),scope.actorId());
        if (rows.size()>LIMIT) return blocked();
        var seen=new HashSet<String>();
        var items=new ArrayList<Item>();
        for (var row:rows) {
            var item=row.item();
            if (!row.proven() || row.company()<=0 || row.storeOrg()<=0 || row.store()<=0 || row.mappingRevision()<=0
                    || row.currentOrg()<=0 || row.currentStore()<=0 || item.businessDate()==null || !seen.add(item.signingId())) return blocked();
            if (row.company()!=scope.companyId()) continue;
            if ((row.storeOrg()==scope.storeOrgId())!=(row.store()==scope.storeBusinessId())) return blocked();
            if (row.storeOrg()!=scope.storeOrgId()) continue;
            if (row.broker()!=scope.brokerId() || (requiredMapping>0 && row.mappingRevision()!=requiredMapping)) return blocked();
            items.add(item);
        }
        return new Snapshot(false,List.copyOf(items));
    }

    private static boolean exact(String expected,byte[] actual) {
        return expected!=null && actual!=null && actual.length==32 && expected.equals(HexFormat.of().formatHex(actual));
    }

    private static Snapshot blocked() { return new Snapshot(true,List.of()); }
    record Item(String signingId,long listingId,String holdId,long registrationRevision,long listingVersion,
                String materialDigest,LocalDate businessDate) { }
    record Snapshot(boolean blocked,List<Item> items) { }
    private record Candidate(boolean proven,long broker,long company,long storeOrg,long store,long mappingRevision,
                             long currentOrg,long currentStore,Item item) { }
}
