package com.bkanent.listing.mapper;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.bkanent.listing.entity.ListingEntity;

import java.util.Collection;
import java.util.List;

public interface ListingMapper extends BaseMapper<ListingEntity> {
    String APPROVED_PRIMARY_SIGNING = """
            SELECT 1 FROM listing_signing_primary_hold h
            JOIN listing_signing_registration r ON r.signing_id=h.signing_id AND r.initial_hold_id=h.hold_id
            JOIN listing_signing_draft d ON d.draft_id=r.draft_id AND d.listing_id=h.listing_id
            WHERE h.listing_id=listing_info.id AND r.status='APPROVED'
            """;

    /** One authoritative read-back of bounded trusted IDs; an index hit never confers prospect eligibility. */
    default List<ListingEntity> selectProspectReadback(Collection<Long> ids) {
        if (ids.isEmpty()) return List.of();
        return selectList(new LambdaQueryWrapper<ListingEntity>()
                .in(ListingEntity::getId, ids)
                .eq(ListingEntity::getStatus, "ON_SALE")
                .notExists(APPROVED_PRIMARY_SIGNING));
    }
}
