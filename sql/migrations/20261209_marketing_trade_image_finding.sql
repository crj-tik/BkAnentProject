-- Actual findings against an exact private review packet. No approval or channel effect.
CREATE TABLE IF NOT EXISTS marketing_trade_image_finding (
    finding_id CHAR(40) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    packet_id CHAR(40) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    actor_user_id BIGINT NOT NULL,
    request_id VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    request_hash BINARY(32) NOT NULL,
    reason_code VARCHAR(48) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    recorded_ms BIGINT NOT NULL,
    CONSTRAINT uq_trade_image_finding_packet UNIQUE (packet_id),
    CONSTRAINT uq_trade_image_finding_request UNIQUE (actor_user_id,request_id),
    CONSTRAINT fk_trade_image_finding_packet FOREIGN KEY (packet_id)
        REFERENCES marketing_trade_image_review_packet(packet_id),
    CONSTRAINT ck_trade_image_finding_reason CHECK (reason_code IN (
        'ADDRESS_OR_LOCATION','FACE_OR_CONTACT','DOCUMENT_OR_TRANSACTION_DETAIL','COMBINED_IDENTIFICATION_RISK',
        'USAGE_EVIDENCE_MISSING','SALE_OR_APPOINTMENT_CLAIM'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
