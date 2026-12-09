-- Scan durable revocation facts, separate from channel rights and actual delivery.
CREATE TABLE IF NOT EXISTS marketing_derivative_notice_checkpoint (
    revocation_id VARCHAR(36) NOT NULL PRIMARY KEY,
    after_image_uuid CHAR(36) NULL,
    completed BOOLEAN NOT NULL DEFAULT FALSE,
    CONSTRAINT fk_deriv_notice_scan_revocation FOREIGN KEY (revocation_id)
        REFERENCES marketing_derivative_root_revocation(revocation_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS marketing_derivative_notice_pending (
    publication_id CHAR(36) NOT NULL PRIMARY KEY,
    revocation_id VARCHAR(36) NOT NULL,
    image_uuid CHAR(36) NOT NULL,
    image_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    creator_user_id BIGINT NOT NULL,
    affected_since TIMESTAMP(6) NOT NULL,
    CONSTRAINT fk_deriv_notice_publication FOREIGN KEY (publication_id)
        REFERENCES marketing_root_derivative_publication(publication_id),
    CONSTRAINT fk_deriv_notice_revocation FOREIGN KEY (revocation_id)
        REFERENCES marketing_derivative_root_revocation(revocation_id),
    CONSTRAINT ck_deriv_notice_creator CHECK (creator_user_id>0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
