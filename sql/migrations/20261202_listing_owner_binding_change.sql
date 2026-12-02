USE bk_listing;

CREATE TABLE IF NOT EXISTS listing_owner_binding_change (
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    actor_user_id BIGINT NOT NULL,
    request_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    listing_id BIGINT NOT NULL,
    delist_record_id BIGINT NULL,
    previous_owner_customer_id BIGINT NULL,
    owner_customer_id BIGINT NULL,
    listing_status VARCHAR(32) NOT NULL,
    expected_version BIGINT NOT NULL,
    resulting_version BIGINT NOT NULL,
    decided_at TIMESTAMP(6) NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_listing_owner_change_request (actor_user_id,request_id),
    UNIQUE KEY uk_listing_owner_change_version (listing_id,resulting_version),
    KEY idx_listing_owner_change_cycle (listing_id,delist_record_id,resulting_version),
    CONSTRAINT fk_listing_owner_change_listing FOREIGN KEY (listing_id) REFERENCES listing_info(id),
    CONSTRAINT fk_listing_owner_change_snapshot FOREIGN KEY (delist_record_id) REFERENCES listing_delist_snapshot(delist_record_id),
    CONSTRAINT ck_listing_owner_change_draft CHECK (
        listing_status IN ('PENDING_REVIEW','OFFLINE') AND (delist_record_id IS NULL OR listing_status='OFFLINE')
        AND expected_version>=0 AND resulting_version-1=expected_version
        AND (owner_customer_id IS NULL OR owner_customer_id>0)
    )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
