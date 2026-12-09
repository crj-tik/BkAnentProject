-- Planned viewing and actual viewing have distinct sources and lifecycles.
CREATE TABLE IF NOT EXISTS listing_viewing_appointment (
    appointment_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    listing_id BIGINT NOT NULL,
    listing_version BIGINT NOT NULL,
    inquiry_id BIGINT NOT NULL,
    buyer_id BIGINT NOT NULL,
    actor_user_id BIGINT NOT NULL,
    broker_id BIGINT NOT NULL,
    request_id VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    request_hash BINARY(32) NOT NULL,
    planned_ms BIGINT NOT NULL,
    created_ms BIGINT NOT NULL,
    status VARCHAR(32) NOT NULL,
    CONSTRAINT uq_listing_viewing_appointment_req UNIQUE (actor_user_id,request_id),
    CONSTRAINT fk_listing_viewing_appointment_listing FOREIGN KEY (listing_id) REFERENCES listing_info(id),
    KEY idx_listing_viewing_appointment_planned (listing_id,status,planned_ms,appointment_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
