package com.bkanent.listing.source;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import org.springframework.jdbc.core.JdbcTemplate;

/** 同一原门店仍能续办的正式预约，只投影业务引用；不等于实际带看或授权接管。 */
final class ListingHandoffFormalAppointmentFacts {
    private static final int LIMIT=64;
    private final JdbcTemplate jdbc;

    ListingHandoffFormalAppointmentFacts(JdbcTemplate jdbc) { this.jdbc=Objects.requireNonNull(jdbc); }

    Snapshot inspect(ListingHandoffSigningDraftFacts.StoreScope scope) {
        return inspect(scope,0);
    }

    Snapshot inspect(ListingHandoffSigningDraftFacts.StoreScope scope,long requiredMapping) {
        if (scope==null || !scope.valid()) return blocked();
        // 只问当前未来正式预约；逾预约时间不表示有实际带看，取消也留在原历史不交接。
        // 尚未证明来源的未来预约要阻断，不能先按门店内联再把漏项伪装为空。
        var rows=jdbc.query("""
                SELECT a.appointment_id,a.listing_id,a.listing_version,a.planned_ms,a.status,a.broker_id,a.request_hash,
                       o.company_id,o.attributed_store_org_id,o.attributed_store_business_id,o.attributed_mapping_version,
                       o.business_date,o.command_digest,o.customer_evidence_digest,
                       CASE WHEN l.id IS NOT NULL AND l.deleted=0 AND l.status='ON_SALE' AND l.version=a.listing_version
                            AND o.appointment_id IS NOT NULL AND o.actor_user_id=a.actor_user_id AND o.broker_id=a.broker_id
                            AND o.listing_id=a.listing_id AND o.listing_version=a.listing_version AND o.inquiry_id=a.inquiry_id
                            AND o.planned_ms=a.planned_ms AND o.command_id=a.request_id
                            AND a.created_ms>0 AND a.planned_ms>a.created_ms
                            AND NOT EXISTS (SELECT 1 FROM listing_viewing_appointment_cancellation n
                                WHERE n.source_type='FORMAL' AND n.appointment_id=a.appointment_id)
                            AND NOT EXISTS (SELECT 1 FROM listing_signing_appointment_cancellation s
                                WHERE s.source_type='FORMAL' AND s.appointment_id=a.appointment_id)
                            AND NOT EXISTS (SELECT 1 FROM listing_signing_primary_hold h
                                JOIN listing_signing_registration r ON r.signing_id=h.signing_id AND r.initial_hold_id=h.hold_id
                                JOIN listing_signing_draft d ON d.draft_id=r.draft_id AND d.listing_id=h.listing_id
                                WHERE h.listing_id=a.listing_id AND r.status='APPROVED')
                        THEN 1 ELSE 0 END AS exact
                FROM listing_viewing_appointment a
                LEFT JOIN listing_viewing_appointment_day_store_origin o ON o.appointment_id=a.appointment_id
                LEFT JOIN listing_info l ON l.id=a.listing_id
                WHERE a.actor_user_id=? AND a.planned_ms>UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))*1000
                    AND (BINARY a.status<>'CANCELLED' OR NOT (
                        EXISTS (SELECT 1 FROM listing_viewing_appointment_cancellation n
                            WHERE n.source_type='FORMAL' AND n.appointment_id=a.appointment_id AND n.listing_id=a.listing_id
                                AND n.actor_user_id=a.actor_user_id AND n.broker_id=a.broker_id)
                        OR EXISTS (SELECT 1 FROM listing_signing_appointment_cancellation s
                            WHERE s.source_type='FORMAL' AND s.appointment_id=a.appointment_id AND s.listing_id=a.listing_id
                                AND s.appointment_actor_user_id=a.actor_user_id AND s.broker_id=a.broker_id)))
                ORDER BY a.appointment_id LIMIT 65
                """,(r,n)->{
            var row=r.getBytes("request_hash");
            var digest=r.getString("command_digest");
            var customer=r.getString("customer_evidence_digest");
            boolean exact="SCHEDULED".equals(r.getString("status")) && r.getBoolean("exact") && row!=null && row.length==32
                    && HexFormat.of().formatHex(row).equals(digest) && customer!=null && customer.matches("[a-f0-9]{64}");
            return new Candidate(exact,r.getLong("broker_id"),r.getLong("company_id"),r.getLong("attributed_store_org_id"),
                    r.getLong("attributed_store_business_id"),r.getLong("attributed_mapping_version"),
                    new Item(r.getString("appointment_id"),r.getLong("listing_id"),r.getLong("listing_version"),
                            r.getLong("planned_ms"),r.getObject("business_date",LocalDate.class),digest));
        },scope.actorId());
        if (rows.size()>LIMIT) return blocked();
        var matches=new ArrayList<Item>();
        var seen=new HashSet<String>();
        for (var row:rows) {
            var item=row.item();
            if (!row.exact() || !seen.add(item.appointmentId()) || row.company()<=0 || row.org()<=0 || row.store()<=0
                    || row.mappingVersion()<=0 || item.businessDate()==null) return blocked();
            if (row.company()!=scope.companyId()) continue;
            if ((row.org()==scope.storeOrgId())!=(row.store()==scope.storeBusinessId())) return blocked();
            if (row.org()!=scope.storeOrgId()) continue;
            if (row.broker()!=scope.brokerId() || (requiredMapping>0 && row.mappingVersion()!=requiredMapping)) return blocked();
            matches.add(item);
        }
        return new Snapshot(false,List.copyOf(matches));
    }

    private static Snapshot blocked() { return new Snapshot(true,List.of()); }
    record Item(String appointmentId,long listingId,long listingVersion,long plannedMs,LocalDate businessDate,String commandDigest) { }
    record Snapshot(boolean blocked,List<Item> items) { }
    private record Candidate(boolean exact,long broker,long company,long org,long store,long mappingVersion,Item item) { }
}
