-- Capture only new, real ON_SALE -> OFFLINE transitions. Do not reconstruct old facts from drafts.
USE bk_listing;

CREATE TABLE IF NOT EXISTS listing_delist_snapshot (
    delist_record_id BIGINT NOT NULL,
    listing_id BIGINT NOT NULL,
    listing_version BIGINT NOT NULL COMMENT 'Version of the ON_SALE facts before delisting',
    owner_customer_id BIGINT NULL COMMENT 'Customer profile, not the responsible platform user',
    title VARCHAR(128) NULL,
    address VARCHAR(255) NULL,
    layout VARCHAR(32) NULL,
    area DECIMAL(10,2) NULL,
    asking_price_yuan DECIMAL(16,2) NULL,
    PRIMARY KEY (delist_record_id),
    UNIQUE KEY uk_listing_delist_version (listing_id, listing_version),
    CONSTRAINT fk_listing_delist_record FOREIGN KEY (delist_record_id) REFERENCES listing_status_record (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
