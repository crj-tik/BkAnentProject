-- Root image authoring grants only; never treated as downstream use or channel rights.
CREATE TABLE IF NOT EXISTS marketing_derivative_application (
    application_id VARCHAR(36) NOT NULL PRIMARY KEY,
    requester_id BIGINT NOT NULL,
    request_id VARCHAR(80) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    source_uuid CHAR(36) NOT NULL,
    source_revision BIGINT NOT NULL,
    source_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    requested_use VARCHAR(500) NOT NULL,
    prior_decision_id VARCHAR(36) NULL,
    requested_at TIMESTAMP(6) NOT NULL,
    UNIQUE KEY uq_derivative_requester_request (requester_id,request_id),
    UNIQUE KEY uq_derivative_reapplication (prior_decision_id),
    KEY idx_derivative_source (source_uuid,requester_id),
    CONSTRAINT ck_derivative_source_scope CHECK (requester_id>0 AND source_revision>0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS marketing_derivative_decision (
    decision_id VARCHAR(36) NOT NULL PRIMARY KEY,
    application_id VARCHAR(36) NOT NULL,
    decided_by BIGINT NOT NULL,
    decided_at TIMESTAMP(6) NOT NULL,
    outcome VARCHAR(8) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    rejection_reason VARCHAR(1000) NULL,
    UNIQUE KEY uq_derivative_application_decision (application_id),
    CONSTRAINT fk_derivative_decision_application FOREIGN KEY (application_id) REFERENCES marketing_derivative_application(application_id),
    CONSTRAINT ck_derivative_decision_outcome CHECK ((outcome='APPROVE' AND rejection_reason IS NULL)
      OR (outcome='REJECT' AND rejection_reason IS NOT NULL AND CHAR_LENGTH(TRIM(rejection_reason))>0))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS marketing_derivative_root_grant (
    grant_id VARCHAR(36) NOT NULL PRIMARY KEY,
    decision_id VARCHAR(36) NOT NULL,
    UNIQUE KEY uq_derivative_grant_decision (decision_id),
    CONSTRAINT fk_derivative_grant_decision FOREIGN KEY (decision_id) REFERENCES marketing_derivative_decision(decision_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
