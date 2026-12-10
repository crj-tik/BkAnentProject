-- Append a version to the exact original item; never rewrite actual viewing facts.
CREATE TABLE IF NOT EXISTS customer_temporary_actual_viewing_feedback (
    revision_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    trip_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    listing_id BIGINT NOT NULL,
    feedback_version BIGINT NOT NULL,
    confirmed_by_user_id BIGINT NOT NULL,
    broker_id BIGINT NOT NULL,
    confirmed_ms BIGINT NOT NULL,
    request_id VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    intention VARCHAR(240) NULL,
    liked VARCHAR(1000) NULL,
    concerns VARCHAR(1000) NULL,
    next_step VARCHAR(1000) NULL,
    PRIMARY KEY (revision_id),
    UNIQUE KEY uk_temp_actual_feedback_version (trip_id, listing_id, feedback_version),
    UNIQUE KEY uk_temp_actual_feedback_request (confirmed_by_user_id, request_id),
    CONSTRAINT fk_temp_actual_feedback_item FOREIGN KEY (trip_id, listing_id)
        REFERENCES customer_temporary_actual_viewing_item(trip_id, listing_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
