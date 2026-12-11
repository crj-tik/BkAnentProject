package com.bkanent.marketing.draft;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.util.HexFormat;
import java.util.UUID;

final class TradeMarketingImageGroupSubmissionLedger {
    private static final HexFormat HEX = HexFormat.of();
    private static final String SELECT = """
            SELECT submission_id,group_id,draft_id,revision,group_hash,content_digest,listing_version,basis_ref,submitted_ms
            FROM marketing_trade_image_group_submission WHERE actor_user_id=?
            """;
    private final JdbcTemplate jdbc;

    TradeMarketingImageGroupSubmissionLedger(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    static boolean exists(JdbcTemplate jdbc, String id, long actor, long revision) {
        return jdbc.queryForObject("""
                SELECT COUNT(*) FROM marketing_trade_image_group_submission WHERE draft_id=? AND actor_user_id=? AND revision=?
                """, Long.class, id, actor, revision) != 0;
    }

    TradeMarketingImageCandidateService.GroupSubmissionReceipt byRequest(long actor, String request) {
        return find(SELECT + " AND request_id=?", actor, request);
    }

    TradeMarketingImageCandidateService.GroupSubmissionReceipt byGroup(long actor, String draft, String group) {
        return find(SELECT + " AND draft_id=? AND group_id=?", actor, draft, group);
    }

    TradeMarketingImageCandidateService.GroupSubmissionReceipt insert(long actor, String request,
            TradeMarketingImageCandidateService.GroupReceipt group) {
        String id = "mgs-" + UUID.randomUUID();
        long now = System.currentTimeMillis();
        int rows = jdbc.update("""
                INSERT INTO marketing_trade_image_group_submission(submission_id,group_id,draft_id,revision,actor_user_id,
                    request_id,group_hash,content_digest,listing_version,basis_ref,submitted_ms) VALUES (?,?,?,?,?,?,?,?,?,?,?)
                """, id, group.groupId(), group.draftId(), group.revision(), actor, request, HEX.parseHex(group.groupHash()),
                HEX.parseHex(group.contentDigest()), group.listingVersion(), group.basisRef(), now);
        if (rows != 1) throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        return receipt(id, group.groupId(), group.draftId(), group.revision(), group.groupHash(), group.contentDigest(),
                group.listingVersion(), group.basisRef(), now);
    }

    private TradeMarketingImageCandidateService.GroupSubmissionReceipt find(String query, Object... params) {
        return jdbc.query(query, (r, n) -> receipt(r.getString(1), r.getString(2), r.getString(3), r.getLong(4),
                HEX.formatHex(r.getBytes(5)), HEX.formatHex(r.getBytes(6)), r.getString(7), r.getString(8),
                r.getLong(9)), params).stream().findFirst().orElse(null);
    }

    private static TradeMarketingImageCandidateService.GroupSubmissionReceipt receipt(String id, String groupId,
            String draft, long revision, String hash, String content, String listingVersion, String basis, long millis) {
        return new TradeMarketingImageCandidateService.GroupSubmissionReceipt(id, groupId, draft, revision, hash, content,
                listingVersion, basis, Instant.ofEpochMilli(millis), "SUBMITTED_AWAITING_REVIEW_ROUTING", false);
    }
}
