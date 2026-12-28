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

    // 新推荐与预约同样只认原结束及其后的真实复挂牌，不能用仍显示在售的字段代替。
    String UNRESTORED_APPROVED_SIGNING = """
            SELECT 1 FROM listing_signing_approval a
            WHERE a.listing_id=listing_info.id AND NOT EXISTS (
              SELECT 1 FROM listing_signing_registration r
              JOIN listing_signing_draft d ON d.draft_id=r.draft_id AND d.listing_id=a.listing_id
              LEFT JOIN listing_transfer_termination t ON t.listing_id=a.listing_id AND t.approval_id=a.approval_id
                AND t.signing_id=a.signing_id AND t.released_hold_id=a.hold_id
                AND t.revision_before=a.revision_after AND t.revision_after=t.revision_before+1
                AND t.terminated_ms>=a.approved_ms
              LEFT JOIN listing_transfer_completion c ON c.listing_id=a.listing_id AND c.signing_id=a.signing_id
                AND c.approval_id=a.approval_id AND c.hold_id=a.hold_id AND c.signing_revision=a.revision_after
                AND c.confirmed_ms>=a.approved_ms
              LEFT JOIN listing_transfer_void_effect e ON e.listing_id=a.listing_id AND e.approval_id=a.approval_id
                AND e.signing_id=a.signing_id AND e.released_hold_id=a.hold_id AND e.completion_id=c.completion_id
                AND e.revision_before=a.revision_after AND e.revision_after=e.revision_before+1
                AND e.listing_version_after=e.listing_version_before+1 AND e.effected_ms>=c.confirmed_ms
                AND EXISTS(SELECT 1 FROM listing_transfer_void_confirmation f
                  JOIN listing_status_record off ON off.id=e.status_record_id AND off.listing_id=e.listing_id
                    AND off.action='TRANSFER_VOID_OFFLINE' AND off.to_status='OFFLINE' AND off.from_status IN ('ON_SALE','SOLD')
                    AND off.request_id=f.confirmation_id AND off.operator_user_id=f.reviewer_user_id
                  WHERE f.confirmation_id=e.confirmation_id AND f.completion_id=c.completion_id
                    AND f.proposer_user_id<>f.reviewer_user_id AND f.confirmed_ms>=c.confirmed_ms AND e.effected_ms>=f.confirmed_ms)
              JOIN listing_application app ON app.listing_id=a.listing_id AND app.type='RELIST' AND app.status='APPROVED'
              JOIN listing_application_review v ON v.application_id=app.application_id AND v.listing_id=app.listing_id
                AND v.reviewed_submitted_version=app.submitted_version AND v.resulting_version=app.submitted_version+1
                AND v.decision='APPROVE' AND v.application_status='APPROVED' AND v.listing_status='ON_SALE'
                AND v.resulting_version<=listing_info.version AND v.decided_at<=CURRENT_TIMESTAMP
              JOIN listing_status_record on_record ON on_record.id=v.status_record_id AND on_record.listing_id=v.listing_id
                AND on_record.action='LISTING_APPROVED' AND on_record.from_status='OFFLINE' AND on_record.to_status='ON_SALE'
                AND on_record.request_id=v.review_id AND on_record.operator_user_id=v.reviewer_user_id
              WHERE r.signing_id=a.signing_id AND r.initial_hold_id=a.hold_id AND r.status='CANCELLED'
                AND NOT EXISTS(SELECT 1 FROM listing_signing_primary_hold h WHERE h.listing_id=a.listing_id AND h.signing_id=a.signing_id)
                AND ((t.termination_id IS NOT NULL AND c.completion_id IS NULL AND r.registration_revision=t.revision_after
                    AND TIMESTAMPDIFF(MICROSECOND,FROM_UNIXTIME(0),v.decided_at)>t.terminated_ms*1000)
                  OR (t.termination_id IS NULL AND e.confirmation_id IS NOT NULL AND r.registration_revision=e.revision_after
                    AND app.delist_record_id=e.status_record_id AND app.submitted_version>=e.listing_version_after AND on_record.id>e.status_record_id
                    AND TIMESTAMPDIFF(MICROSECOND,FROM_UNIXTIME(0),v.decided_at)>e.effected_ms*1000))
                AND NOT EXISTS(SELECT 1 FROM listing_signing_approval later WHERE later.listing_id=a.listing_id
                    AND later.approved_ms>a.approved_ms
                    AND TIMESTAMPDIFF(MICROSECOND,FROM_UNIXTIME(0),v.decided_at)>later.approved_ms*1000)
            )
            """;
    String UNVERIFIED_SIGNING_FACTS = """
            SELECT 1 FROM listing_signing_registration r JOIN listing_signing_draft d ON d.draft_id=r.draft_id
              WHERE d.listing_id=listing_info.id AND r.status='APPROVED' AND NOT EXISTS(
                SELECT 1 FROM listing_signing_approval a
                  JOIN listing_signing_primary_hold h ON h.hold_id=a.hold_id AND h.signing_id=a.signing_id AND h.listing_id=a.listing_id
                  WHERE a.listing_id=d.listing_id AND a.signing_id=r.signing_id AND a.hold_id=r.initial_hold_id
                    AND a.revision_after=r.registration_revision)
            UNION ALL SELECT 1 FROM listing_transfer_completion c WHERE c.listing_id=listing_info.id
              AND NOT EXISTS(SELECT 1 FROM listing_signing_approval a WHERE a.listing_id=c.listing_id
                AND a.approval_id=c.approval_id AND a.signing_id=c.signing_id AND a.hold_id=c.hold_id
                AND a.revision_after=c.signing_revision AND a.approved_ms<=c.confirmed_ms)
            """;

    /** One authoritative read-back of bounded trusted IDs; an index hit never confers prospect eligibility. */
    default List<ListingEntity> selectProspectReadback(Collection<Long> ids) {
        if (ids.isEmpty()) return List.of();
        return selectList(new LambdaQueryWrapper<ListingEntity>()
                .in(ListingEntity::getId, ids)
                .eq(ListingEntity::getStatus, "ON_SALE")
                .notExists(APPROVED_PRIMARY_SIGNING)
                .notExists(UNRESTORED_APPROVED_SIGNING)
                .notExists(UNVERIFIED_SIGNING_FACTS));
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
