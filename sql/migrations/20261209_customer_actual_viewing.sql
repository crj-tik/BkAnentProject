-- Actual viewing records are distinct from appointments and generic customer follow-ups.
CREATE TABLE IF NOT EXISTS customer_actual_viewing_trip (
    trip_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    buyer_id BIGINT NOT NULL,
    owner_user_id BIGINT NOT NULL,
    broker_id BIGINT NOT NULL,
    request_id VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    request_hash BINARY(32) NOT NULL,
    recorded_ms BIGINT NOT NULL,
    PRIMARY KEY (trip_id),
    UNIQUE KEY uk_actual_viewing_request (owner_user_id, request_id),
    KEY idx_actual_viewing_buyer (buyer_id, owner_user_id, recorded_ms, trip_id),
    CONSTRAINT fk_actual_viewing_buyer FOREIGN KEY (buyer_id) REFERENCES customer_profile(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
CREATE TABLE IF NOT EXISTS customer_actual_viewing_item (
    trip_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    ordinal_no INT NOT NULL,
    listing_id BIGINT NOT NULL,
    source_inquiry_id BIGINT NOT NULL,
    checked_listing_version VARCHAR(255) NOT NULL,
    occurred_ms BIGINT NOT NULL,
    intention VARCHAR(240) NULL,
    liked VARCHAR(1000) NULL,
    concerns VARCHAR(1000) NULL,
    next_step VARCHAR(1000) NULL,
    PRIMARY KEY (trip_id, listing_id),
    UNIQUE KEY uk_actual_viewing_order (trip_id, ordinal_no),
    CONSTRAINT fk_actual_viewing_trip FOREIGN KEY (trip_id) REFERENCES customer_actual_viewing_trip(trip_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
