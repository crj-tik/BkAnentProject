package com.bkanent.listing.mapper;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.bkanent.listing.entity.ListingEntity;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.Collection;
import java.util.List;
import java.util.Set;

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

    // 列表和确切复核同认原经办材料及有效办结时序；矛盾事实不可当新案例，也不是办结后作废。
    @Select("""
            <script>
            SELECT l.id AS listingId, l.version AS listingVersion, l.status AS actualListingStatus, l.district_code AS districtCode,
            <choose>
                <when test="completed">c.completion_id AS basisId, c.transferred_ms AS observedMs</when>
                <otherwise>a.approval_id AS basisId, a.approved_ms AS observedMs</otherwise>
            </choose>
            FROM listing_info l
            JOIN listing_signing_primary_hold h ON h.listing_id=l.id
            JOIN listing_signing_registration r ON r.signing_id=h.signing_id AND r.initial_hold_id=h.hold_id
            JOIN listing_signing_draft d ON d.draft_id=r.draft_id AND d.listing_id=l.id AND d.seller_profile_id=l.owner_customer_id
            JOIN listing_signing_approval a ON a.signing_id=r.signing_id AND a.hold_id=h.hold_id
                AND a.listing_id=l.id AND a.revision_after=r.registration_revision
            <if test="completed">
                JOIN listing_transfer_completion c ON c.listing_id=l.id AND c.signing_id=r.signing_id
                    AND c.approval_id=a.approval_id AND c.hold_id=h.hold_id AND c.signing_revision=r.registration_revision
                JOIN listing_transfer_submission s ON s.submission_id=c.submission_id AND s.signing_id=r.signing_id
                    AND s.listing_id=l.id AND s.approval_id=a.approval_id AND s.hold_id=h.hold_id
                    AND s.signing_revision=r.registration_revision AND s.evidence_revision=c.evidence_revision
                    AND s.content_digest=c.content_digest AND s.reported_transfer_ms=c.transferred_ms
                    AND s.actor_user_id=r.actor_user_id AND s.broker_id=d.broker_id
                    AND c.confirmed_ms &gt;= s.submitted_ms AND c.confirmed_ms &gt;= c.transferred_ms
            </if>
            WHERE l.deleted=0 AND l.version &gt;= 0 AND r.status='APPROVED'
              AND r.actor_user_id=#{actor} AND d.actor_user_id=#{actor}
              AND (l.owner_user_id=#{actor}
                <if test="broker != null">
                    OR (l.owner_user_id IS NULL AND l.broker_id=#{broker} AND d.broker_id=#{broker})
                </if>
              )
            <choose>
                <when test="completed">
                    AND l.status IN ('ON_SALE','SOLD')
                    AND NOT EXISTS (SELECT 1 FROM listing_transfer_void_confirmation invalidated WHERE invalidated.completion_id=c.completion_id)
                    AND NOT EXISTS (SELECT 1 FROM listing_transfer_submission newer
                                    WHERE newer.signing_id=r.signing_id AND newer.evidence_revision &gt; c.evidence_revision)
                    AND NOT EXISTS (SELECT 1 FROM listing_transfer_return t
                                    WHERE t.listing_id=c.listing_id AND t.signing_id=c.signing_id
                                      AND t.submission_id=c.submission_id AND t.evidence_revision=c.evidence_revision)
                    AND NOT EXISTS (SELECT 1 FROM listing_transfer_termination t
                                    WHERE t.listing_id=c.listing_id AND t.signing_id=c.signing_id
                                      AND t.approval_id=c.approval_id AND t.released_hold_id=c.hold_id
                                      AND t.revision_before=c.signing_revision)
                    AND NOT EXISTS (SELECT 1 FROM listing_signing_cancellation t
                                    WHERE t.listing_id=c.listing_id AND t.signing_id=c.signing_id
                                      AND t.released_hold_id=c.hold_id)
                </when>
                <otherwise>
                    AND l.status='ON_SALE'
                    AND NOT EXISTS (SELECT 1 FROM listing_transfer_completion any_completion
                                    WHERE any_completion.signing_id=r.signing_id)
                </otherwise>
            </choose>
            <if test="!includes.isEmpty()">
                AND l.status IN
                <foreach collection="includes" item="status" open="(" separator="," close=")">#{status}</foreach>
            </if>
            <if test="!excludes.isEmpty()">
                AND l.status NOT IN
                <foreach collection="excludes" item="status" open="(" separator="," close=")">#{status}</foreach>
            </if>
            <if test="afterId != null"> AND l.id &gt; #{afterId} </if>
            <if test="exactId != null"> AND l.id = #{exactId} </if>
            ORDER BY l.id ASC LIMIT #{limit}
            </script>
            """)
    List<TradeCandidate> selectTradeMarketingCandidates(@Param("completed") boolean completed, @Param("afterId") Long afterId,
                                                        @Param("limit") int limit, @Param("actor") long actor, @Param("broker") Long broker,
                                                        @Param("exactId") Long exactId, @Param("includes") Set<String> includes,
                                                        @Param("excludes") Set<String> excludes);

    record TradeCandidate(long listingId, long listingVersion, String actualListingStatus, String districtCode, String basisId, long observedMs) { }
}
