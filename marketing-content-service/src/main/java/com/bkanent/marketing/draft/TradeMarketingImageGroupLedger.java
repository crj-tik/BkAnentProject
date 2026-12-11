package com.bkanent.marketing.draft;

import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

final class TradeMarketingImageGroupLedger {
    private static final ObjectMapper CANONICAL = new ObjectMapper();
    private static final HexFormat HEX = HexFormat.of();
    private static final String SELECT = """
            SELECT g.group_id,g.draft_id,g.revision,g.actor_user_id,g.group_hash,g.saved_ms,a.content_digest,
                   a.listing_version,a.basis_ref,
                   a.candidate_id,a.image_uuid,a.image_revision,a.image_hash,g.preview_a_hash,g.preview_a_png,
                   b.candidate_id,b.image_uuid,b.image_revision,b.image_hash,g.preview_b_hash,g.preview_b_png,
                   b.content_digest,b.listing_version,b.basis_ref,a.marketing_use,b.marketing_use
            FROM marketing_trade_image_group_evidence g
            LEFT JOIN marketing_trade_image_candidate a ON a.candidate_id=g.candidate_a_id
              AND a.actor_user_id=g.actor_user_id AND a.draft_id=g.draft_id AND a.revision=g.revision
            LEFT JOIN marketing_trade_image_candidate b ON b.candidate_id=g.candidate_b_id
              AND b.actor_user_id=g.actor_user_id AND b.draft_id=g.draft_id AND b.revision=g.revision
            WHERE g.actor_user_id=?
            """;
    private final JdbcTemplate jdbc;

    TradeMarketingImageGroupLedger(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    Evidence byRequest(long actor, String requestId) {
        return jdbc.query(SELECT + " AND g.request_id=?", TradeMarketingImageGroupLedger::row, actor, requestId)
                .stream().findFirst().orElse(null);
    }

    Evidence byId(long actor, String draftId, String groupId) {
        return jdbc.query(SELECT + " AND g.draft_id=? AND g.group_id=?", TradeMarketingImageGroupLedger::row,
                actor, draftId, groupId).stream().findFirst().orElse(null);
    }

    Evidence insert(String requestId, Scope scope, Entry first, Entry second) {
        var entries = List.of(first, second);
        var value = new Evidence("mtg-" + UUID.randomUUID(), scope, digest(scope, entries),
                Instant.ofEpochMilli(System.currentTimeMillis()), entries);
        // 两份 PNG 同行插入；没有可单独提交的首图或次图。
        var a = first.selection();
        var b = second.selection();
        int written = jdbc.update("""
                INSERT INTO marketing_trade_image_group_evidence(group_id,draft_id,revision,actor_user_id,
                    request_id,group_hash,candidate_a_id,preview_a_hash,preview_a_png,
                    candidate_b_id,preview_b_hash,preview_b_png,saved_ms) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)
                """, value.groupId(), scope.draftId(), scope.revision(), scope.actor(), requestId,
                HEX.parseHex(value.groupHash()), a.candidateId(), HEX.parseHex(a.previewSha256()), first.png(),
                b.candidateId(), HEX.parseHex(b.previewSha256()), second.png(), value.savedAt().toEpochMilli());
        if (written != 1) throw unavailable();
        return value;
    }

    private static Evidence row(ResultSet row, int index) throws SQLException {
        byte[] aDigest = row.getBytes(7);
        byte[] bDigest = row.getBytes(22);
        if (aDigest == null || bDigest == null || !java.util.Arrays.equals(aDigest, bDigest)
                || !row.getString(8).equals(row.getString(23)) || !row.getString(9).equals(row.getString(24))
                || !"COMPLETED_CASE".equals(row.getString(25)) || !"COMPLETED_CASE".equals(row.getString(26))) {
            throw unavailable();
        }
        var scope = new Scope(row.getLong(4), row.getString(2), row.getLong(3), HEX.formatHex(aDigest),
                row.getString(8), row.getString(9));
        var entries = List.of(entry(row, 10), entry(row, 16));
        String expected = HEX.formatHex(row.getBytes(5));
        // 只读冻结版；候选关系、带标字节或顺序损坏均不能现场重渲染掩盖。
        if (entries.get(0).selection().imageUuid().equals(entries.get(1).selection().imageUuid())
                || !expected.equals(digest(scope, entries))) throw unavailable();
        return new Evidence(row.getString(1), scope, expected, Instant.ofEpochMilli(row.getLong(6)), entries);
    }

    private static Entry entry(ResultSet row, int start) throws SQLException {
        var selection = new TradeMarketingImageCandidateService.GroupImage(row.getString(start), row.getString(start + 1),
                row.getLong(start + 2), row.getString(start + 3), HEX.formatHex(row.getBytes(start + 4)));
        byte[] png = row.getBytes(start + 5);
        if (png == null || !selection.previewSha256().equals(AuthzCanonicalHash.bodyHash(png))) throw unavailable();
        return new Entry(selection, png);
    }

    private static String digest(Scope scope, List<Entry> entries) {
        var ordered = new ArrayList<List<?>>();
        ordered.add(List.of("marketing.case.image-group:v1", scope.actor(), scope.draftId(), scope.revision(),
                scope.contentDigest(), scope.listingVersion(), scope.basisRef(), entries.size()));
        for (int i = 0; i < entries.size(); i++) {
            var image = entries.get(i).selection();
            ordered.add(List.of(i + 1, image.candidateId(), image.imageUuid(), image.imageVersion(),
                    image.imageHash(), image.previewSha256()));
        }
        try {
            return AuthzCanonicalHash.bodyHash(CANONICAL.writeValueAsBytes(ordered));
        } catch (JsonProcessingException failed) {
            throw unavailable();
        }
    }

    private static AuthzException unavailable() { return new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE); }

    record Scope(long actor, String draftId, long revision, String contentDigest, String listingVersion, String basisRef) {}
    record Entry(TradeMarketingImageCandidateService.GroupImage selection, byte[] png) {
        Entry { png = png.clone(); }
        @Override public byte[] png() { return png.clone(); }
    }
    record Evidence(String groupId, Scope scope, String groupHash, Instant savedAt, List<Entry> entries) {
        Evidence { entries = List.copyOf(entries); }
        TradeMarketingImageCandidateService.GroupReceipt receipt() {
            return new TradeMarketingImageCandidateService.GroupReceipt(groupId, scope.draftId(), scope.revision(),
                    scope.contentDigest(), scope.listingVersion(), scope.basisRef(), groupHash, savedAt,
                    entries.stream().map(Entry::selection).toList(), "FROZEN_BEFORE_REVIEW", false);
        }
    }
}
