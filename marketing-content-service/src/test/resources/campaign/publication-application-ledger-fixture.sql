CREATE TABLE IF NOT EXISTS marketing_v2_publication_application (
    application_id CHAR(36) NOT NULL,
    company_id BIGINT NOT NULL,
    applicant_user_id BIGINT NOT NULL,
    request_key BINARY(32) NOT NULL,
    request_fingerprint BINARY(32) NOT NULL,
    state VARCHAR(24) NOT NULL,
    checked_at_ms BIGINT NULL,
    outcome_json CLOB NULL,
    PRIMARY KEY (application_id),
    CONSTRAINT uq_mvpa_request UNIQUE (company_id, applicant_user_id, request_key),
    CONSTRAINT ck_mvpa_evidence CHECK (
        (state = 'PENDING' AND checked_at_ms IS NULL AND outcome_json IS NULL)
        OR (state IN ('ACCEPTED','RETURNED_TO_DRAFT') AND checked_at_ms IS NOT NULL AND outcome_json IS NOT NULL
           )
    )
);
