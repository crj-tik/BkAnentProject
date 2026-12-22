-- 原生成功回执前向登记；不从旧作者、图库共享或旧使用许可补数据。
CREATE TABLE IF NOT EXISTS marketing_publication_original_authority (
    work_uuid CHAR(36) NOT NULL,
    company_id BIGINT NOT NULL,
    original_user_id BIGINT NOT NULL,
    current_holder_user_id BIGINT NOT NULL,
    authority_version BIGINT NOT NULL,
    batch_id CHAR(36) NOT NULL,
    item_id CHAR(36) NOT NULL,
    original_hash CHAR(64) NOT NULL,
    verified_at_ms BIGINT NOT NULL,
    PRIMARY KEY (work_uuid),
    CONSTRAINT fk_mpoa_original FOREIGN KEY (work_uuid) REFERENCES marketing_draft_image_success(image_uuid),
    CONSTRAINT ck_mpoa_subject CHECK (company_id>0 AND original_user_id>0 AND current_holder_user_id>0
        AND authority_version>0 AND verified_at_ms>0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

-- 新许可原权属证据和撤回证据另存，旧 2220 行保持原样、不自动获认可。
CREATE TABLE IF NOT EXISTS marketing_publication_work_grant_proof (
    grant_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    company_id BIGINT NOT NULL,
    granted_by_user_id BIGINT NOT NULL,
    request_uuid CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    grant_authority_version BIGINT NOT NULL,
    grant_source_ref VARCHAR(80) NOT NULL,
    revoked_by_user_id BIGINT NULL,
    revoked_at_ms BIGINT NULL,
    revoke_authority_version BIGINT NULL,
    revoke_source_ref VARCHAR(80) NULL,
    PRIMARY KEY (grant_id),
    CONSTRAINT uk_mpwgp_request UNIQUE (company_id,granted_by_user_id,request_uuid),
    CONSTRAINT fk_mpwgp_grant FOREIGN KEY (grant_id) REFERENCES marketing_publication_work_grant(grant_id),
    CONSTRAINT ck_mpwgp_revoke CHECK ((revoked_by_user_id IS NULL AND revoked_at_ms IS NULL
            AND revoke_authority_version IS NULL AND revoke_source_ref IS NULL)
        OR (revoked_by_user_id IS NOT NULL AND revoked_at_ms IS NOT NULL
            AND revoke_authority_version IS NOT NULL AND revoke_source_ref IS NOT NULL
            AND revoked_by_user_id>0 AND revoked_at_ms>0 AND revoke_authority_version>0))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
