-- A plan for a verified temporary buyer, never a formal inquiry or actual viewing.
CREATE TABLE IF NOT EXISTS listing_temporary_viewing_appointment (
    appointment_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
    listing_id BIGINT NOT NULL,
    listing_version BIGINT NOT NULL,
    temporary_buyer_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    actor_user_id BIGINT NOT NULL,
    broker_id BIGINT NOT NULL,
    request_id VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    request_hash BINARY(32) NOT NULL,
    planned_ms BIGINT NOT NULL,
    created_ms BIGINT NOT NULL,
    status VARCHAR(32) NOT NULL,
    UNIQUE KEY uk_listing_temp_appointment_req (actor_user_id,request_id),
    KEY idx_listing_temp_appointment_date (listing_id,status,planned_ms,appointment_id),
    CONSTRAINT fk_listing_temp_appointment_listing FOREIGN KEY (listing_id) REFERENCES listing_info(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
