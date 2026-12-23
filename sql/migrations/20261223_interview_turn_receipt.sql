USE bk_interview;
-- 本人原话轮的不可重放收据；不补猜历史、未处理/已处理结果，绝不记录场次票据。
CREATE TABLE IF NOT EXISTS interview_turn_receipt (
    session_id BIGINT NOT NULL,
    request_key VARCHAR(61) CHARACTER SET ascii COLLATE ascii_general_ci NOT NULL,
    actor_id BIGINT NOT NULL,
    input_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    receipt_status VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    reply MEDIUMTEXT NULL,
    closed TINYINT NULL,
    error_code VARCHAR(48) CHARACTER SET ascii COLLATE ascii_bin NULL,
    accepted_at_ms BIGINT NOT NULL,
    PRIMARY KEY (session_id, request_key),
    CONSTRAINT fk_interview_turn_receipt_session FOREIGN KEY (session_id) REFERENCES interview_session(id),
    CONSTRAINT ck_interview_turn_receipt_status CHECK (receipt_status IN
        ('PROCESSING','WAIT','COMPLETED','FAILED','OUTCOME_UNKNOWN'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
