-- 默认无目标和授权正本；仅受理站内部门目标，不包含外部账号或投递设置。
CREATE TABLE IF NOT EXISTS marketing_independent_text_department_target (
    target_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    company_id BIGINT NOT NULL,
    department_id BIGINT NOT NULL,
    target_version BIGINT NOT NULL,
    active TINYINT NOT NULL,
    PRIMARY KEY(target_id),
    CONSTRAINT uq_independent_text_department_target UNIQUE(company_id,department_id),
    CONSTRAINT chk_independent_text_department_target CHECK (company_id>0 AND department_id>0 AND target_version>0 AND active IN (0,1))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
CREATE TABLE IF NOT EXISTS marketing_independent_text_department_grant (
    target_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    actor_user_id BIGINT NOT NULL,
    target_version BIGINT NOT NULL,
    grant_version BIGINT NOT NULL,
    credential_epoch BIGINT NOT NULL,
    active TINYINT NOT NULL,
    PRIMARY KEY(target_id,actor_user_id),
    CONSTRAINT fk_independent_text_department_grant FOREIGN KEY(target_id) REFERENCES marketing_independent_text_department_target(target_id),
    CONSTRAINT chk_independent_text_department_grant CHECK (actor_user_id>0 AND target_version>0 AND grant_version>0
        AND credential_epoch>0 AND active IN (0,1))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
CREATE TABLE IF NOT EXISTS marketing_independent_text_department_application (
    application_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    work_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    original_revision BIGINT NOT NULL,
    original_sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    review_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    decision_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    company_id BIGINT NOT NULL,
    department_id BIGINT NOT NULL,
    actor_user_id BIGINT NOT NULL,
    target_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    target_version BIGINT NOT NULL,
    grant_version BIGINT NOT NULL,
    credential_epoch BIGINT NOT NULL,
    command_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    command_sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    scope_sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    accepted_ms BIGINT NOT NULL,
    PRIMARY KEY(application_id),
    CONSTRAINT uq_independent_text_department_application_work UNIQUE(work_id,original_revision),
    CONSTRAINT uq_independent_text_department_application_command UNIQUE(company_id,actor_user_id,command_id),
    CONSTRAINT fk_independent_text_department_application_work FOREIGN KEY(work_id) REFERENCES marketing_independent_text_draft(work_id),
    CONSTRAINT fk_independent_text_department_application_review FOREIGN KEY(decision_id) REFERENCES marketing_independent_text_review_decision(decision_id),
    CONSTRAINT fk_independent_text_department_application_target FOREIGN KEY(target_id) REFERENCES marketing_independent_text_department_target(target_id),
    CONSTRAINT chk_independent_text_department_application CHECK (original_revision=1 AND company_id>0 AND department_id>0
        AND actor_user_id>0 AND target_version>0 AND grant_version>0 AND credential_epoch>0 AND accepted_ms>0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
