-- V2 作品授权独立存储；不从旧版许可生成任何记录。
CREATE TABLE IF NOT EXISTS marketing_publication_work_grant (
    grant_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    grant_version BIGINT NOT NULL,
    company_id BIGINT NOT NULL,
    approver_user_id BIGINT NOT NULL,
    grantee_user_id BIGINT NOT NULL,
    work_uuid CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    channel VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    granted_at_ms BIGINT NOT NULL,
    valid_from_ms BIGINT NOT NULL,
    expires_at_ms BIGINT NULL,
    purpose_note VARCHAR(1000) NULL,
    revoked_at_ms BIGINT NULL,
    PRIMARY KEY (grant_id),
    CONSTRAINT ck_mpw_grant_scope CHECK (grant_version = 1 AND company_id > 0 AND approver_user_id > 0
        AND grantee_user_id > 0 AND approver_user_id <> grantee_user_id AND channel = 'XIAOHONGSHU'),
    CONSTRAINT ck_mpw_grant_time CHECK (valid_from_ms >= granted_at_ms
        AND (expires_at_ms IS NULL OR expires_at_ms > valid_from_ms)
        AND (revoked_at_ms IS NULL OR revoked_at_ms >= granted_at_ms))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
