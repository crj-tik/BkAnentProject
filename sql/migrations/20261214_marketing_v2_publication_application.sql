-- V2 申请证据独立保存；不迁移旧审核、稿件、发布计划或回执。
CREATE TABLE IF NOT EXISTS marketing_v2_publication_application (
    application_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    company_id BIGINT NOT NULL,
    applicant_user_id BIGINT NOT NULL,
    request_key BINARY(32) NOT NULL,
    request_fingerprint BINARY(32) NOT NULL,
    state VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    checked_at_ms BIGINT NULL,
    outcome_json LONGTEXT NULL,
    PRIMARY KEY (application_id),
    CONSTRAINT uq_mvpa_request UNIQUE (company_id, applicant_user_id, request_key),
    CONSTRAINT ck_mvpa_evidence CHECK (
        (state = 'PENDING' AND checked_at_ms IS NULL AND outcome_json IS NULL)
        OR (state IN ('ACCEPTED','RETURNED_TO_DRAFT') AND checked_at_ms IS NOT NULL AND outcome_json IS NOT NULL
            AND JSON_VALID(outcome_json))
    )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
