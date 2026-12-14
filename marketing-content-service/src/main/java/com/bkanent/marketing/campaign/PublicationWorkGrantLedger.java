package com.bkanent.marketing.campaign;

import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** V2 内部授权账本；不注册路由，也不读取旧版确切图版权限。 */
public final class PublicationWorkGrantLedger {
    public static final String CHANNEL = "XIAOHONGSHU";
    private final JdbcTemplate jdbc;

    public PublicationWorkGrantLedger(JdbcTemplate jdbc) {
        this.jdbc = Objects.requireNonNull(jdbc);
    }

    // 调用方须先核实批准人有作品管理权；账本本身不受理客户端提交的授权声明。
    public UUID recordApproval(Approval approval) {
        Objects.requireNonNull(approval);
        UUID grantId = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO marketing_publication_work_grant
                    (grant_id, grant_version, company_id, approver_user_id, grantee_user_id, work_uuid,
                     channel, granted_at_ms, valid_from_ms, expires_at_ms, purpose_note)
                VALUES (?, 1, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, grantId.toString(), approval.companyId(), approval.approverUserId(),
                approval.granteeUserId(), approval.workUuid().toString(), CHANNEL,
                epochMillis(approval.grantedAt()), epochMillis(approval.validFrom()),
                approval.expiresAt() == null ? null : epochMillis(approval.expiresAt()), approval.purposeNote());
        return grantId;
    }

    // 只有可信批准人可撤回本笔记录；并发或重试不会覆盖第一次撤权时间。
    public boolean revoke(UUID grantId, long companyId, long approverUserId, Instant revokedAt) {
        Objects.requireNonNull(grantId);
        if (companyId <= 0 || approverUserId <= 0) {
            throw new IllegalArgumentException("无效的撤权主体");
        }
        long revokedMs = epochMillis(revokedAt);
        return jdbc.update("""
                UPDATE marketing_publication_work_grant
                SET revoked_at_ms = ?
                WHERE grant_id = ? AND company_id = ? AND approver_user_id = ?
                  AND granted_at_ms <= ? AND revoked_at_ms IS NULL
                """, revokedMs, grantId.toString(), companyId, approverUserId, revokedMs) == 1;
    }

    // 仅验证指定授权的当前用途。没有匹配记录即拒绝；到期瞬间已失效，说明文本不参与核验。
    // 稿件的确切版本仍由后续申请固定；本账本既不选版本，也不允许借用其他作品。
    public Optional<GrantEvidence> findActive(UUID grantId, long companyId, long userId,
            UUID workUuid, String channel, Instant observedAt) {
        if (grantId == null || companyId <= 0 || userId <= 0 || workUuid == null || !CHANNEL.equals(channel)) {
            return Optional.empty();
        }
        long observedMs = epochMillis(observedAt);
        return jdbc.query("""
                SELECT grant_version, granted_at_ms, valid_from_ms, expires_at_ms
                FROM marketing_publication_work_grant
                WHERE grant_id = ? AND company_id = ? AND grantee_user_id = ? AND work_uuid = ? AND channel = ?
                  AND valid_from_ms <= ? AND (expires_at_ms IS NULL OR expires_at_ms > ?)
                  AND revoked_at_ms IS NULL
                """, (rs, row) -> {
                    Long expiresAt = rs.getObject("expires_at_ms", Long.class);
                    return new GrantEvidence(grantId, rs.getLong("grant_version"), userId, workUuid, channel,
                            Instant.ofEpochMilli(rs.getLong("granted_at_ms")),
                            Instant.ofEpochMilli(rs.getLong("valid_from_ms")),
                            expiresAt == null ? null : Instant.ofEpochMilli(expiresAt));
                }, grantId.toString(), companyId, userId, workUuid.toString(), channel, observedMs, observedMs)
                .stream().findFirst();
    }

    private static long epochMillis(Instant instant) {
        return Objects.requireNonNull(instant).toEpochMilli();
    }

    public record Approval(long companyId, long approverUserId, long granteeUserId, UUID workUuid,
                           String channel, Instant grantedAt, Instant validFrom, Instant expiresAt, String purposeNote) {
        public Approval {
            Objects.requireNonNull(workUuid);
            long grantedMs = epochMillis(grantedAt);
            long validMs = epochMillis(validFrom);
            // 时点按毫秒记账，拒绝会被截断且提前生效的授权边界。
            if (grantedAt.getNano() % 1_000_000 != 0 || validFrom.getNano() % 1_000_000 != 0
                    || (expiresAt != null && expiresAt.getNano() % 1_000_000 != 0)
                    || companyId <= 0 || approverUserId <= 0 || granteeUserId <= 0 || approverUserId == granteeUserId
                    || !CHANNEL.equals(channel) || validMs < grantedMs
                    || (expiresAt != null && epochMillis(expiresAt) <= validMs)
                    || (purposeNote != null && purposeNote.codePointCount(0, purposeNote.length()) > 1000)) {
                throw new IllegalArgumentException("无效的作品授权范围或期限");
            }
        }
    }

    public record GrantEvidence(UUID grantId, long grantVersion, long granteeUserId, UUID workUuid,
                                String channel, Instant grantedAt, Instant validFrom, Instant expiresAt) {
    }
}
