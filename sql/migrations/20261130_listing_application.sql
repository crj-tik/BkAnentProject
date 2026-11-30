-- New submissions only. A PENDING row is an application, not a listing approval.
USE bk_listing;

CREATE TABLE IF NOT EXISTS listing_application (
    application_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    listing_id BIGINT NOT NULL,
    type VARCHAR(16) NOT NULL,
    submitted_version BIGINT NOT NULL,
    delist_record_id BIGINT NULL,
    snapshot_version BIGINT NULL,
    actor_user_id BIGINT NOT NULL,
    request_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    request_hash BINARY(32) NOT NULL,
    owner_customer_id BIGINT NOT NULL,
    title VARCHAR(128) NOT NULL,
    address VARCHAR(255) NOT NULL,
    layout VARCHAR(32) NOT NULL,
    area DECIMAL(10,2) NOT NULL,
    asking_price_yuan DECIMAL(16,2) NOT NULL,
    submitted_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    status VARCHAR(24) NOT NULL,
    active_listing_id BIGINT GENERATED ALWAYS AS (CASE WHEN status='PENDING' THEN listing_id ELSE NULL END) STORED,
    PRIMARY KEY (application_id),
    UNIQUE KEY uk_listing_application_request (actor_user_id, request_id),
    UNIQUE KEY uk_listing_application_pending (active_listing_id),
    CONSTRAINT fk_listing_application_listing FOREIGN KEY (listing_id) REFERENCES listing_info (id),
    CONSTRAINT fk_listing_application_delist FOREIGN KEY (delist_record_id) REFERENCES listing_delist_snapshot (delist_record_id),
    CONSTRAINT ck_listing_application_baseline CHECK (
        (type='FIRST' AND delist_record_id IS NULL AND snapshot_version IS NULL) OR
        (type='RELIST' AND delist_record_id IS NOT NULL AND snapshot_version IS NOT NULL)
    ),
    CONSTRAINT ck_listing_application_facts CHECK (submitted_version>=0 AND owner_customer_id>0 AND area>0 AND asking_price_yuan>0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
