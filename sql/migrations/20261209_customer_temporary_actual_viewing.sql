-- Additive: no fake formal customer, inquiry or rewriting an existing actual viewing.
CREATE TABLE IF NOT EXISTS customer_temporary_actual_viewing_trip (
    trip_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    temporary_buyer_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    owner_user_id BIGINT NOT NULL,
    broker_id BIGINT NOT NULL,
    request_id VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    request_hash BINARY(32) NOT NULL,
    recorded_ms BIGINT NOT NULL,
    PRIMARY KEY (trip_id),
    UNIQUE KEY uk_temp_viewing_request (owner_user_id,request_id),
    KEY idx_temp_viewing_history (temporary_buyer_ref,owner_user_id,recorded_ms,trip_id),
    CONSTRAINT fk_temp_viewing_owner FOREIGN KEY (temporary_buyer_ref,owner_user_id)
        REFERENCES customer_temporary_buyer_owner(buyer_ref,owner_user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS customer_temporary_actual_viewing_item (
    trip_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    ordinal_no INT NOT NULL,
    listing_id BIGINT NOT NULL,
    verified_listing_version BIGINT NOT NULL,
    occurred_ms BIGINT NOT NULL,
    time_basis VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    intention VARCHAR(240),
    liked VARCHAR(1000),
    concerns VARCHAR(1000),
    next_step VARCHAR(1000),
    PRIMARY KEY (trip_id,listing_id),
    UNIQUE KEY uk_temp_viewing_order (trip_id,ordinal_no),
    CONSTRAINT fk_temp_viewing_trip FOREIGN KEY (trip_id) REFERENCES customer_temporary_actual_viewing_trip(trip_id),
    CONSTRAINT ck_temp_viewing_basis CHECK (time_basis IN ('ON_SALE_AT_CHECK','BEFORE_SIGNING_APPROVAL'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
