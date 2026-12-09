-- Append-only cancellation receipts; planned appointments remain visible in their original tables.
CREATE TABLE IF NOT EXISTS listing_viewing_appointment_cancellation (
    cancellation_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
    source_type VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    appointment_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    listing_id BIGINT NOT NULL,
    actor_user_id BIGINT NOT NULL,
    broker_id BIGINT NOT NULL,
    request_id VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    request_hash BINARY(32) NOT NULL,
    reason VARCHAR(600) NOT NULL,
    cancelled_ms BIGINT NOT NULL,
    UNIQUE KEY uk_appointment_cancel_request (actor_user_id,request_id),
    UNIQUE KEY uk_appointment_cancel_target (source_type,appointment_id),
    CONSTRAINT fk_appointment_cancel_listing FOREIGN KEY (listing_id) REFERENCES listing_info(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
