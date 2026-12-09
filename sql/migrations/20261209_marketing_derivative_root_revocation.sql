-- Root-only revocation: an appended fact; the immutable original approval remains readable.
CREATE TABLE IF NOT EXISTS marketing_derivative_root_revocation (
    revocation_id VARCHAR(36) NOT NULL PRIMARY KEY,
    grant_id VARCHAR(36) NOT NULL,
    revoked_by BIGINT NOT NULL,
    revoked_at TIMESTAMP(6) NOT NULL,
    UNIQUE KEY uq_derivative_grant_revocation (grant_id),
    CONSTRAINT fk_derivative_revocation_grant FOREIGN KEY (grant_id) REFERENCES marketing_derivative_root_grant(grant_id),
    CONSTRAINT ck_derivative_revocation_actor CHECK (revoked_by>0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
