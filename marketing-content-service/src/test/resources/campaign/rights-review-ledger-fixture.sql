CREATE TABLE marketing_publication_right (
    right_id VARCHAR(36) PRIMARY KEY,
    account_id BIGINT NOT NULL,
    binding_version BIGINT NOT NULL,
    content_id VARCHAR(40) NOT NULL,
    content_revision BIGINT NOT NULL,
    content_hash CHAR(64) DEFAULT 'aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa' NOT NULL,
    image_uuid CHAR(36) NOT NULL,
    image_version BIGINT NOT NULL,
    image_hash CHAR(64) DEFAULT 'aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa' NOT NULL,
    purpose VARCHAR(40) DEFAULT 'SALES_PROMOTION' NOT NULL,
    revoked_at TIMESTAMP(6)
);
