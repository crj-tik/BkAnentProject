-- 一次双图送审只有一个人工决定。保留既有确认表及编号，并补齐旧回执的互斥凭据。
CREATE TABLE IF NOT EXISTS marketing_trade_image_group_decision (
    submission_id CHAR(40) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    decision_id CHAR(40) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    actor_user_id BIGINT NOT NULL,
    request_id VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    decision_kind VARCHAR(12) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    reason_code VARCHAR(48) CHARACTER SET ascii COLLATE ascii_bin,
    decided_ms BIGINT NOT NULL,
    CONSTRAINT uq_trade_image_group_decision_id UNIQUE (decision_id),
    CONSTRAINT uq_trade_image_group_decision_request UNIQUE (actor_user_id,request_id),
    CONSTRAINT fk_trade_image_group_decision_submission FOREIGN KEY (submission_id)
        REFERENCES marketing_trade_image_group_submission(submission_id),
    CONSTRAINT ck_trade_image_group_decision_reason CHECK (
        (decision_kind='CONFIRM' AND reason_code IS NULL)
        OR (decision_kind='RETURN' AND reason_code IS NOT NULL AND reason_code IN
            ('ADDRESS_OR_LOCATION','FACE_OR_CONTACT','DOCUMENT_OR_TRANSACTION_DETAIL',
             'COMBINED_IDENTIFICATION_RISK','USAGE_EVIDENCE_MISSING','SALE_OR_APPOINTMENT_CLAIM')))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

INSERT INTO marketing_trade_image_group_decision(submission_id,decision_id,actor_user_id,request_id,decision_kind,reason_code,decided_ms)
SELECT c.submission_id,c.confirmation_id,c.actor_user_id,c.request_id,'CONFIRM',NULL,c.confirmed_ms
FROM marketing_trade_image_group_confirmation c
WHERE NOT EXISTS (
    SELECT 1 FROM marketing_trade_image_group_decision d WHERE d.submission_id=c.submission_id
);
