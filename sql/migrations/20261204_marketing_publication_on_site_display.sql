-- Marketing-local ON_SITE presentation only. No backfill from provider receipts, Studio, or the image library.
CREATE TABLE IF NOT EXISTS marketing_publication_site_version (
    attempt_id CHAR(36) NOT NULL,
    account_id BIGINT NOT NULL,
    target_id VARCHAR(128) NOT NULL,
    published_at TIMESTAMP(6) NOT NULL,
    display_mode VARCHAR(24) NOT NULL,
    hidden_at TIMESTAMP(6) NULL,
    hidden_reason VARCHAR(16) NULL,
    hide_evidence CHAR(36) NULL,
    PRIMARY KEY (attempt_id),
    UNIQUE KEY uk_marketing_site_version_target (account_id, target_id, attempt_id),
    CONSTRAINT fk_marketing_site_version_attempt FOREIGN KEY (attempt_id)
        REFERENCES marketing_publication_delivery_attempt (attempt_id),
    CONSTRAINT ck_marketing_site_version_mode CHECK (display_mode IN ('IMAGE_ROWS','INDIVISIBLE_VERSION')),
    CONSTRAINT ck_marketing_site_version_hidden CHECK (
        (hidden_at IS NULL AND hidden_reason IS NULL AND hide_evidence IS NULL)
        OR (hidden_at IS NOT NULL AND hidden_reason IS NOT NULL AND hide_evidence IS NOT NULL
            AND (hidden_reason = 'SUPERSEDED' OR (hidden_reason = 'RIGHTS_LOSS' AND display_mode = 'INDIVISIBLE_VERSION')))
    )
) ENGINE=InnoDB DEFAULT CHARACTER SET ascii COLLATE ascii_bin;

CREATE TABLE IF NOT EXISTS marketing_publication_site_head (
    account_id BIGINT NOT NULL,
    target_id VARCHAR(128) NOT NULL,
    attempt_id CHAR(36) NOT NULL,
    display_revision BIGINT NOT NULL,
    revision_token CHAR(36) NOT NULL,
    PRIMARY KEY (account_id, target_id),
    CONSTRAINT fk_marketing_site_head_version FOREIGN KEY (account_id, target_id, attempt_id)
        REFERENCES marketing_publication_site_version (account_id, target_id, attempt_id),
    CONSTRAINT ck_marketing_site_head_revision CHECK (display_revision > 0)
) ENGINE=InnoDB DEFAULT CHARACTER SET ascii COLLATE ascii_bin;

CREATE TABLE IF NOT EXISTS marketing_publication_site_image (
    attempt_id CHAR(36) NOT NULL,
    image_uuid CHAR(36) NOT NULL,
    hidden_at TIMESTAMP(6) NULL,
    hide_evidence CHAR(36) NULL,
    PRIMARY KEY (attempt_id, image_uuid),
    CONSTRAINT fk_marketing_site_image_version FOREIGN KEY (attempt_id)
        REFERENCES marketing_publication_site_version (attempt_id),
    CONSTRAINT fk_marketing_site_image_use FOREIGN KEY (attempt_id, image_uuid)
        REFERENCES marketing_publication_delivery_use (attempt_id, image_uuid),
    CONSTRAINT ck_marketing_site_image_hidden CHECK (
        (hidden_at IS NULL AND hide_evidence IS NULL) OR (hidden_at IS NOT NULL AND hide_evidence IS NOT NULL)
    )
) ENGINE=InnoDB DEFAULT CHARACTER SET ascii COLLATE ascii_bin;
