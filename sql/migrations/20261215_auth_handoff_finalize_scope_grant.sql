-- 一次明确申请与独立复核，待核申请不构成任何专项目的权限。
CREATE TABLE IF NOT EXISTS auth_handoff_finalize_scope_request (
    request_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
    request_version BIGINT NOT NULL,
    command_key CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    configure_event_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    configured_by BIGINT NOT NULL,
    reviewer_user_id BIGINT NOT NULL,
    company_id BIGINT NOT NULL,
    department_id BIGINT NOT NULL,
    store_org_id BIGINT NOT NULL,
    store_business_id BIGINT NOT NULL,
    store_org_revision BIGINT NOT NULL,
    prior_grant_version BIGINT NOT NULL,
    request_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    valid_from DATETIME(6) NOT NULL,
    valid_until DATETIME(6) NOT NULL,
    reviewed_by BIGINT NULL,
    review_event_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    review_key CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
    decided_at DATETIME(6) NULL,
    UNIQUE KEY uk_handoff_scope_config_command(configured_by,command_key),
    UNIQUE KEY uk_handoff_scope_review_command(reviewed_by,review_key),
    CONSTRAINT chk_handoff_scope_request CHECK (request_version>0 AND prior_grant_version>=0 AND configured_by<>reviewer_user_id
        AND department_id<>store_org_id AND store_org_revision>0 AND valid_until>valid_from
        AND ((reviewed_by IS NULL AND review_event_id IS NULL AND review_key IS NULL AND decided_at IS NULL)
          OR (reviewed_by IS NOT NULL AND reviewed_by<>configured_by AND reviewed_by<>reviewer_user_id
             AND review_event_id IS NOT NULL AND review_key IS NOT NULL AND decided_at IS NOT NULL)))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 专项办结双范围仅保存正本；本次无授予入口、种子、角色或默认管理员权限。
CREATE TABLE IF NOT EXISTS auth_handoff_finalize_scope_grant (
    grant_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
    grant_version BIGINT NOT NULL,
    reviewer_user_id BIGINT NOT NULL,
    company_id BIGINT NOT NULL,
    department_id BIGINT NOT NULL,
    store_org_id BIGINT NOT NULL,
    store_business_id BIGINT NOT NULL,
    store_org_revision BIGINT NOT NULL,
    operation_code VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    configured_by BIGINT NOT NULL,
    configure_event_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    valid_from DATETIME(6) NOT NULL,
    valid_until DATETIME(6) NOT NULL,
    revoked_at DATETIME(6) NULL,
    request_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    reviewed_by BIGINT NOT NULL,
    review_event_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    UNIQUE KEY uk_handoff_finalize_scope (reviewer_user_id,company_id,department_id,store_org_id),
    CONSTRAINT fk_handoff_scope_request FOREIGN KEY (request_id) REFERENCES auth_handoff_finalize_scope_request(request_id),
    CONSTRAINT fk_handoff_scope_reviewer FOREIGN KEY (reviewer_user_id) REFERENCES user_account(id),
    CONSTRAINT fk_handoff_scope_configurator FOREIGN KEY (configured_by) REFERENCES user_account(id),
    CONSTRAINT fk_handoff_scope_company FOREIGN KEY (company_id) REFERENCES auth_org_unit(id),
    CONSTRAINT fk_handoff_scope_department FOREIGN KEY (department_id) REFERENCES auth_org_unit(id),
    CONSTRAINT fk_handoff_scope_store FOREIGN KEY (store_org_id) REFERENCES auth_org_unit(id),
    CONSTRAINT chk_handoff_scope_exact CHECK (grant_version>0 AND reviewer_user_id>0
        AND company_id>0 AND department_id>0 AND store_org_id>0 AND department_id<>store_org_id
        AND store_business_id>0 AND store_org_revision>0 AND configured_by>0 AND configured_by<>reviewer_user_id
        AND reviewed_by>0 AND reviewed_by<>configured_by AND reviewed_by<>reviewer_user_id
        AND operation_code='marketing.handoff.finalize' AND valid_until>valid_from)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
