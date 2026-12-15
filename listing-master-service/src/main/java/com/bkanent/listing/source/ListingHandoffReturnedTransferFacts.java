package com.bkanent.listing.source;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import org.springframework.jdbc.core.JdbcTemplate;

/** 本域只读门店证据，不是交接授权或部门证据，不注册外部入口。 */
final class ListingHandoffReturnedTransferFacts {
    private static final int LIMIT = 64;
    private final JdbcTemplate jdbc;

    ListingHandoffReturnedTransferFacts(JdbcTemplate jdbc) {
        this.jdbc = Objects.requireNonNull(jdbc);
    }

    Snapshot inspect(ListingHandoffSigningDraftFacts.StoreScope scope) { return inspect(scope,0); }

    Snapshot inspect(ListingHandoffSigningDraftFacts.StoreScope scope,long mapping) {
        return inspect(scope, mapping, false);
    }

    PendingSnapshot inspectPending(ListingHandoffSigningDraftFacts.StoreScope scope,long mapping) {
        var current = inspect(scope, mapping, true);
        return new PendingSnapshot(current.blocked(), current.items().stream().map(row -> new PendingItem(
                row.submissionId(), row.listingId(), row.signingId(), row.signingRevision(), row.evidenceRevision(),
                row.businessDate(), row.materialDigest(), row.approvalId(), row.holdId(),
                row.attributedMappingVersion(), row.correction())).toList());
    }

    private Snapshot inspect(ListingHandoffSigningDraftFacts.StoreScope scope,long mapping,boolean pending) {
        if (scope == null || !scope.valid() || pending && mapping < 1) return incomplete();
        // 先从原经办的材料头确定业务类型，不按有门店凭据的行提前过滤。
        var rows = jdbc.query("""
                SELECT r.return_id,s.submission_id,s.listing_id,s.signing_id,s.evidence_revision,s.signing_revision,s.approval_id,s.hold_id,
                       s.broker_id,s.content_digest,reg.registered_company_id,r.request_hash AS return_hash,
                       f.submission_id AS first_id,f.company_id AS first_company,f.business_date AS first_date,
                       f.attributed_store_org_id AS first_org,f.attributed_store_business_id AS first_store,
                       f.material_digest AS first_digest,f.attributed_mapping_version AS first_mapping,
                       c.submission_id AS correction_id,c.company_id AS correction_company,c.business_date AS correction_date,
                       c.attributed_store_org_id AS correction_org,c.attributed_store_business_id AS correction_store,
                       c.material_digest AS correction_digest,c.attributed_mapping_version AS correction_mapping,c.returned_material_digest,prior.content_digest AS prior_digest,
                       CASE WHEN f.submission_id IS NOT NULL AND f.listing_id=s.listing_id AND f.signing_id=s.signing_id
                          AND f.approval_id=s.approval_id AND f.hold_id=s.hold_id AND f.signing_revision=s.signing_revision
                          AND f.evidence_revision=s.evidence_revision AND s.evidence_revision=1
                          AND f.actor_user_id=s.actor_user_id AND f.broker_id=s.broker_id AND f.command_id=s.request_id
                          THEN 1 ELSE 0 END AS first_exact,
                       CASE WHEN c.submission_id IS NOT NULL AND c.listing_id=s.listing_id AND c.signing_id=s.signing_id
                          AND c.approval_id=s.approval_id AND c.hold_id=s.hold_id AND c.signing_revision=s.signing_revision
                          AND c.evidence_revision=s.evidence_revision AND c.returned_evidence_revision=s.evidence_revision-1
                          AND c.actor_user_id=s.actor_user_id AND c.broker_id=s.broker_id AND c.command_id=s.request_id
                          AND prior_return.return_id IS NOT NULL AND prior.submission_id IS NOT NULL
                          THEN 1 ELSE 0 END AS correction_exact,
                       CASE WHEN %s AND reg.status='APPROVED' AND reg.actor_user_id=s.actor_user_id
                           AND reg.registration_revision=s.signing_revision AND h.hold_id IS NOT NULL AND a.approval_id IS NOT NULL
                           AND d.actor_user_id=s.actor_user_id AND d.broker_id=s.broker_id
                           AND l.owner_user_id=s.actor_user_id AND l.broker_id=s.broker_id AND l.owner_customer_id=d.seller_profile_id
                           AND l.deleted=0 AND l.status='ON_SALE'
                           AND NOT EXISTS (SELECT 1 FROM listing_transfer_completion x WHERE x.signing_id=s.signing_id)
                           AND NOT EXISTS (SELECT 1 FROM listing_transfer_termination x WHERE x.signing_id=s.signing_id)
                           AND NOT EXISTS (SELECT 1 FROM listing_signing_cancellation x WHERE x.signing_id=s.signing_id)
                           THEN 1 ELSE 0 END AS live_exact
                FROM %s
                LEFT JOIN listing_signing_registration reg ON reg.signing_id=s.signing_id
                LEFT JOIN listing_signing_draft d ON d.draft_id=reg.draft_id AND d.listing_id=s.listing_id
                LEFT JOIN listing_info l ON l.id=s.listing_id
                LEFT JOIN listing_signing_primary_hold h ON h.listing_id=s.listing_id AND h.signing_id=s.signing_id
                    AND h.hold_id=s.hold_id AND reg.initial_hold_id=h.hold_id
                LEFT JOIN listing_signing_approval a ON a.approval_id=s.approval_id AND a.listing_id=s.listing_id
                    AND a.signing_id=s.signing_id AND a.hold_id=s.hold_id AND a.revision_after=s.signing_revision
                LEFT JOIN listing_transfer_first_day_store_origin f ON f.submission_id=s.submission_id
                LEFT JOIN listing_transfer_correction_day_store_origin c ON c.submission_id=s.submission_id
                LEFT JOIN listing_transfer_submission prior ON prior.submission_id=c.returned_submission_id
                    AND prior.listing_id=s.listing_id AND prior.signing_id=s.signing_id AND prior.approval_id=s.approval_id
                    AND prior.hold_id=s.hold_id AND prior.signing_revision=s.signing_revision
                    AND prior.evidence_revision=c.returned_evidence_revision AND prior.actor_user_id=s.actor_user_id
                    AND prior.broker_id=s.broker_id
                LEFT JOIN listing_transfer_return prior_return ON prior_return.return_id=c.return_id
                    AND prior_return.submission_id=prior.submission_id AND prior_return.listing_id=prior.listing_id
                    AND prior_return.signing_id=prior.signing_id AND prior_return.evidence_revision=prior.evidence_revision
                    AND prior_return.actor_user_id<>prior.actor_user_id AND prior_return.returned_ms>=prior.submitted_ms
                    AND prior_return.returned_ms<=s.submitted_ms
                WHERE s.actor_user_id=?
                    AND NOT EXISTS (SELECT 1 FROM listing_transfer_submission newer
                        WHERE newer.signing_id=s.signing_id AND newer.listing_id=s.listing_id AND newer.approval_id=s.approval_id
                            AND newer.hold_id=s.hold_id AND newer.signing_revision=s.signing_revision AND newer.evidence_revision>s.evidence_revision
                            AND newer.actor_user_id=s.actor_user_id AND newer.broker_id=s.broker_id)
                    %s
                    AND NOT EXISTS (SELECT 1 FROM listing_transfer_termination closed
                        WHERE closed.signing_id=s.signing_id AND closed.listing_id=s.listing_id AND closed.approval_id=s.approval_id
                            AND closed.released_hold_id=s.hold_id AND closed.revision_before=s.signing_revision
                            AND reg.status='CANCELLED' AND reg.registration_revision=closed.revision_after)
                ORDER BY %s LIMIT 65
                """.formatted(
                    pending ? """
                        r.return_id IS NULL AND NOT EXISTS (SELECT 1 FROM listing_transfer_submission drift
                           WHERE drift.signing_id=s.signing_id AND drift.evidence_revision>s.evidence_revision)
                        """ : """
                        r.listing_id=s.listing_id AND r.signing_id=s.signing_id AND r.evidence_revision=s.evidence_revision
                        AND r.actor_user_id<>s.actor_user_id AND r.returned_ms>=s.submitted_ms
                        """,
                    pending ? """
                        listing_transfer_submission s LEFT JOIN listing_transfer_return r ON r.submission_id=s.submission_id
                        """ : "listing_transfer_return r JOIN listing_transfer_submission s ON s.submission_id=r.submission_id",
                    pending ? """
                        AND (r.return_id IS NULL OR r.listing_id<>s.listing_id OR r.signing_id<>s.signing_id
                             OR r.evidence_revision<>s.evidence_revision OR r.actor_user_id=s.actor_user_id
                             OR r.returned_ms<s.submitted_ms)
                        AND NOT EXISTS (SELECT 1 FROM listing_transfer_completion closed
                             WHERE closed.submission_id=s.submission_id AND closed.listing_id=s.listing_id
                               AND closed.signing_id=s.signing_id AND closed.approval_id=s.approval_id
                               AND closed.hold_id=s.hold_id AND closed.signing_revision=s.signing_revision
                               AND closed.evidence_revision=s.evidence_revision AND closed.content_digest=s.content_digest
                               AND closed.transferred_ms=s.reported_transfer_ms AND r.return_id IS NULL)
                        """ : "", pending ? "s.submission_id" : "r.return_id"),
                (rs, index) -> candidate(rs), scope.actorId());
        if (rows.size() > LIMIT) return incomplete();
        var matches = new ArrayList<Item>();
        var identified = new java.util.HashSet<String>();
        for (var row : rows) {
            if (!row.exact() || row.origin() == null) return incomplete();
            var origin = row.origin();
            if (origin.company() != scope.companyId()) continue;
            if ((origin.organization() == scope.storeOrgId()) != (origin.store() == scope.storeBusinessId())) {
                return incomplete();
            }
            if (origin.organization() != scope.storeOrgId()) continue;
            if (row.broker() != scope.brokerId() || !identified.add(row.item().signingId())) return incomplete();
            if (mapping>0 && (origin.mapping()!=mapping || row.item().materialDigest()==null
                    || (!pending && row.item().returnDigest()==null) || row.item().businessDate()==null)) return incomplete();
            matches.add(row.item());
        }
        return new Snapshot(false, List.copyOf(matches));
    }

    private static Candidate candidate(ResultSet row) throws SQLException {
        boolean first = row.getString("first_id") != null;
        boolean correction = row.getString("correction_id") != null;
        String prefix = first ? "first" : "correction";
        String material = hex(row.getBytes("content_digest"));
        Origin origin = first == correction ? null : new Origin(row.getLong(prefix + "_company"),
                row.getLong(prefix + "_org"), row.getLong(prefix + "_store"),row.getLong(prefix+"_mapping"));
        boolean exact = origin != null && row.getBoolean("live_exact") && row.getBoolean(prefix + "_exact")
                && row.getLong("registered_company_id") == origin.company() && origin.company() > 0
                && row.getString(prefix + "_digest").equals(material)
                && (!correction || Objects.equals(row.getString("returned_material_digest"), hex(row.getBytes("prior_digest"))));
        return new Candidate(row.getLong("broker_id"), exact, origin, new Item(row.getString("return_id"),
                row.getString("submission_id"), row.getLong("listing_id"), row.getString("signing_id"),
                row.getLong("signing_revision"), row.getLong("evidence_revision"), row.getObject(prefix + "_date", LocalDate.class),material,hex(row.getBytes("return_hash")),row.getString("approval_id"),
                row.getString("hold_id"),origin==null?0:origin.mapping(),correction));
    }

    private static String hex(byte[] digest) {
        return digest == null || digest.length != 32 ? null : HexFormat.of().formatHex(digest);
    }

    private static Snapshot incomplete() { return new Snapshot(true, List.of()); }

    record Snapshot(boolean blocked, List<Item> items) { }
    record Item(String returnId, String submissionId, long listingId, String signingId, long signingRevision,
                long evidenceRevision, LocalDate businessDate,String materialDigest,String returnDigest,
                String approvalId,String holdId,long attributedMappingVersion,boolean correction) { }

    record PendingSnapshot(boolean blocked,List<PendingItem> items) { }
    record PendingItem(String submissionId,long listingId,String signingId,long signingRevision,
                       long evidenceRevision,LocalDate businessDate,String materialDigest,String approvalId,
                       String holdId,long attributedMappingVersion,boolean correction) { }

    private record Origin(long company, long organization, long store,long mapping) { }
    private record Candidate(long broker, boolean exact, Origin origin, Item item) { }
}
