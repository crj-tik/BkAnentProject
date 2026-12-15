package com.bkanent.customer.service;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import org.springframework.jdbc.core.JdbcTemplate;

/** 仅 Customer 本域的原咨询续办来源，不是授予权限、档案移交或完整 Customer 盘点。 */
final class CustomerInquiryHandoffFacts {
    private static final int LIMIT=64;
    private final JdbcTemplate jdbc;

    CustomerInquiryHandoffFacts(JdbcTemplate jdbc) { this.jdbc=Objects.requireNonNull(jdbc); }

    Snapshot inspect(StoreScope scope) {
        if (scope==null || !scope.valid()) return blocked();
        // 未证旧归属先纳入候选再决定阻断；不能先按原门店过滤后把旧账算零。
        var rows=jdbc.query("""
                SELECT i.id,i.listing_id,i.checked_listing_version,i.status,i.broker_id,o.company_id,
                       o.attributed_store_org_id,o.attributed_store_business_id,o.business_date,o.command_digest,
                       o.attributed_mapping_version,
                       r.request_hash,o.command_id,r.request_id AS receipt_command,
                       CASE WHEN i.owner_user_id=o.actor_user_id AND i.broker_id=o.broker_id
                              AND i.listing_id=o.listing_id AND i.checked_listing_version=o.listing_version
                              AND i.validation_state='CONFIRMED' AND c.owner_user_id=o.actor_user_id
                              AND c.broker_id=o.broker_id AND c.profile_type='CUSTOMER' AND c.deleted=0
                            THEN 1 ELSE 0 END AS exact
                FROM customer_listing_inquiry i
                LEFT JOIN customer_inquiry_day_store_origin o ON o.inquiry_id=i.id
                LEFT JOIN customer_profile c ON c.id=i.customer_id
                LEFT JOIN customer_inquiry_command_receipt r ON r.inquiry_id=i.id AND r.actor_user_id=i.owner_user_id
                   AND r.operation='customer.inquiry.create' AND r.request_id=o.command_id AND r.status='COMPLETED'
                WHERE i.deleted=0 AND i.status<>'CLOSED'
                    AND (i.owner_user_id=? OR (i.owner_user_id IS NULL AND i.broker_id=?))
                ORDER BY i.id LIMIT 65
                """,(r,n)->new Candidate(r.getLong("company_id"),r.getLong("attributed_store_org_id"),r.getLong("attributed_store_business_id"),
                r.getLong("broker_id"),r.getBoolean("exact") && Objects.equals(r.getString("command_id"),r.getString("receipt_command")),r.getString("command_digest"),r.getBytes("request_hash"),
                new Item(r.getLong("id"),r.getLong("listing_id"),r.getString("checked_listing_version"),r.getString("status"),
                        r.getObject("business_date",LocalDate.class),r.getLong("attributed_mapping_version"),r.getString("command_digest"))),scope.actor(),scope.broker());
        if (rows.size()>LIMIT) return blocked();
        var matches=new ArrayList<Item>();
        var seen=new java.util.HashSet<Long>();
        for (var row:rows) {
            if (!List.of("OPEN","FOLLOWING").contains(row.item().phase()) || !row.exact() || row.digest()==null || row.hash()==null || row.hash().length!=32
                    || !row.digest().equals(HexFormat.of().formatHex(row.hash())) || row.item().businessDate()==null || row.item().mappingRevision()<=0
                    || row.company()<=0 || row.org()<=0 || row.store()<=0 || !seen.add(row.item().inquiryId())) return blocked();
            if (row.company()!=scope.company()) continue;
            if ((row.org()==scope.storeOrg())!=(row.store()==scope.storeBusiness())) return blocked();
            if (row.org()!=scope.storeOrg()) continue;
            if (row.broker()!=scope.broker()) return blocked();
            matches.add(row.item());
        }
        return new Snapshot(false,List.copyOf(matches));
    }

    private static Snapshot blocked() { return new Snapshot(true,List.of()); }

    record StoreScope(long company,long storeOrg,long storeBusiness,long actor,long broker) {
        boolean valid() { return company>0 && storeOrg>0 && storeBusiness>0 && actor>0 && broker>0; }
    }

    record Snapshot(boolean blocked,List<Item> items) { }
    record Item(long inquiryId,long listingId,String lastVerifiedListingVersion,String phase,LocalDate businessDate,long mappingRevision,String originDigest) { }
    private record Candidate(long company,long org,long store,long broker,boolean exact,String digest,byte[] hash,Item item) { }
}
