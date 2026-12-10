-- 只保存本人对确切私有预览的人工去识别复核，不提供公开使用许可。
CREATE TABLE IF NOT EXISTS marketing_trade_image_internal_confirmation (
    confirmation_id CHAR(40) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    packet_id CHAR(40) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    actor_user_id BIGINT NOT NULL,
    request_id VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    request_hash BINARY(32) NOT NULL,
    preview_hash BINARY(32) NOT NULL,
    recorded_ms BIGINT NOT NULL,
    CONSTRAINT uq_trade_image_internal_packet UNIQUE (packet_id),
    CONSTRAINT uq_trade_image_internal_request UNIQUE (actor_user_id,request_id),
    CONSTRAINT fk_trade_image_internal_packet FOREIGN KEY (packet_id)
        REFERENCES marketing_trade_image_review_packet(packet_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
