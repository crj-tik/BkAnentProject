-- Target: bk_marketing. Prior recorded evidence may be bound to an exact working revision before draft approval.
CREATE TABLE IF NOT EXISTS marketing_publication_pre_review_right (
    right_id VARCHAR(36) NOT NULL,
    account_id BIGINT NOT NULL,
    binding_version BIGINT NOT NULL,
    content_id VARCHAR(40) NOT NULL,
    working_revision BIGINT NOT NULL,
    working_hash CHAR(64) NOT NULL,
    owner_user_id BIGINT NOT NULL,
    image_uuid VARCHAR(36) NOT NULL,
    image_version BIGINT NOT NULL,
    image_hash CHAR(64) NOT NULL,
    purpose VARCHAR(40) NOT NULL,
    approved_by BIGINT NOT NULL,
    evidence_ref VARCHAR(128) NOT NULL,
    approved_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    revoked_by BIGINT NULL,
    revoked_at TIMESTAMP(6) NULL,
    PRIMARY KEY (right_id),
    KEY idx_publication_pre_review_right (account_id, binding_version, content_id, working_revision, image_uuid),
    CONSTRAINT ck_publication_pre_review_scope CHECK (
        account_id > 0 AND binding_version > 0 AND working_revision > 0
        AND owner_user_id > 0 AND image_version > 0 AND approved_by > 0
        AND CHAR_LENGTH(TRIM(evidence_ref)) > 0
    ),
    CONSTRAINT ck_publication_pre_review_revocation CHECK (
        (revoked_at IS NULL AND revoked_by IS NULL)
        OR (revoked_at IS NOT NULL AND revoked_by IS NOT NULL AND revoked_by > 0)
    )
) ENGINE=InnoDB DEFAULT CHARACTER SET ascii COLLATE ascii_bin;
