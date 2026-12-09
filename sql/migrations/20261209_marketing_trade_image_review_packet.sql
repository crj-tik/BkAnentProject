-- Exact internal review packet. No asset approval, external authorization or channel linkage.
CREATE TABLE IF NOT EXISTS marketing_trade_image_review_packet (
    packet_id CHAR(40) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    candidate_id CHAR(40) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    draft_id CHAR(40) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    revision BIGINT NOT NULL,
    actor_user_id BIGINT NOT NULL,
    request_id VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    request_hash BINARY(32) NOT NULL,
    preview_hash BINARY(32) NOT NULL,
    preview_png MEDIUMBLOB NOT NULL,
    source_observed_ms BIGINT NOT NULL,
    saved_ms BIGINT NOT NULL,
    CONSTRAINT uq_trade_image_review_packet_request UNIQUE (actor_user_id,request_id),
    CONSTRAINT uq_trade_image_review_packet_version UNIQUE (draft_id,revision),
    CONSTRAINT fk_trade_image_review_packet_candidate FOREIGN KEY (candidate_id)
        REFERENCES marketing_trade_image_candidate(candidate_id),
    CONSTRAINT fk_trade_image_review_packet_revision FOREIGN KEY (draft_id,revision)
        REFERENCES marketing_trade_draft_revision(draft_id,revision),
    CONSTRAINT fk_trade_image_review_packet_owner FOREIGN KEY (draft_id,actor_user_id)
        REFERENCES marketing_trade_draft(draft_id,actor_user_id),
    CONSTRAINT ck_trade_image_review_packet_png CHECK (OCTET_LENGTH(preview_png) BETWEEN 45 AND 8388608)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
