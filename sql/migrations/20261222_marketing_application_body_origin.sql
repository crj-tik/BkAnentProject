-- 只建可信正文来源表，不补历史、不添加权限、不启用发布或 MQ。
CREATE TABLE IF NOT EXISTS marketing_application_body_work (
    work_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
    company_id BIGINT NOT NULL,
    author_user_id BIGINT NOT NULL,
    body_sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    origin_kind VARCHAR(20) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    artifact_sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    generation_version INT NULL,
    agent_session_sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    confirmed_save_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    created_ms BIGINT NOT NULL,
    UNIQUE (company_id,author_user_id,confirmed_save_id),
    KEY ix_mabw_exact_body (company_id,body_sha256,author_user_id),
    CHECK(company_id>0 AND author_user_id>0 AND created_ms>0 AND (
        (origin_kind='OWN_WRITTEN' AND artifact_sha256 IS NULL AND generation_version IS NULL)
        OR( origin_kind='AGENT_GENERATED' AND artifact_sha256 IS NOT NULL AND generation_version>0
            AND generation_version IS NOT NULL)))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS marketing_application_body_fingerprint (
    company_id BIGINT NOT NULL,
    body_sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    PRIMARY KEY (company_id,body_sha256),
    CHECK (company_id>0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS marketing_application_body_link (
    draft_id VARCHAR(40) NOT NULL,
    draft_revision BIGINT NOT NULL,
    company_id BIGINT NOT NULL,
    owner_user_id BIGINT NOT NULL,
    body_sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    evidence_kind VARCHAR(20) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    body_work_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
    referenced_grant_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
    recorded_ms BIGINT NOT NULL,
    PRIMARY KEY (draft_id,draft_revision),
    FOREIGN KEY (draft_id,draft_revision) REFERENCES marketing_workflow_draft_revision(content_id,revision_no),
    CHECK(draft_revision>0 AND company_id>0 AND owner_user_id>0 AND recorded_ms>0 AND (
        (evidence_kind='UNKNOWN' AND body_work_id IS NULL AND referenced_grant_id IS NULL)
        OR(evidence_kind IN ('OWN_WRITTEN','AGENT_GENERATED') AND body_work_id IS NOT NULL AND referenced_grant_id IS NULL)
        OR(evidence_kind='LICENSED' AND body_work_id IS NOT NULL AND referenced_grant_id IS NOT NULL)))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

-- 现有具名、有效部门目标的独立申请用途；默认不填充、不含外部账号。
CREATE TABLE IF NOT EXISTS marketing_application_target_binding (
    target_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
    company_id BIGINT NOT NULL,
    department_id BIGINT NOT NULL,
    target_version BIGINT NOT NULL,
    grant_version BIGINT NOT NULL,
    confirmed_by BIGINT NOT NULL,
    credential_epoch BIGINT NOT NULL,
    FOREIGN KEY (target_id,confirmed_by) REFERENCES marketing_independent_text_department_grant(target_id,actor_user_id),
    CHECK (company_id>0 AND department_id>0 AND target_version>0 AND grant_version>0 AND confirmed_by>0 AND credential_epoch>0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
