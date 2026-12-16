-- 只保存本人声明的本地私有文字草稿，声明不构成发布权或版权确认。
CREATE TABLE IF NOT EXISTS marketing_independent_text_draft (
    work_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    company_id BIGINT NOT NULL,
    actor_user_id BIGINT NOT NULL,
    command_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    revision_no BIGINT NOT NULL,
    original_title VARCHAR(160) NOT NULL,
    original_text TEXT NOT NULL,
    content_sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    origin_evidence VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    ingress_binding_sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    signed_scope_sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    recorded_ms BIGINT NOT NULL,
    PRIMARY KEY(work_id),
    CONSTRAINT uq_marketing_independent_text_command UNIQUE(company_id,actor_user_id,command_id),
    CONSTRAINT chk_marketing_independent_text_draft CHECK (company_id>0 AND actor_user_id>0 AND revision_no=1
        AND origin_evidence='DECLARED_ORIGINAL_TEXT' AND recorded_ms>0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
