-- 旧决定不回填理由；新退回与理由由营销域在同一事务中追加。
CREATE TABLE IF NOT EXISTS marketing_trade_draft_return_reason (
    decision_id CHAR(40) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    reason VARCHAR(500) NOT NULL,
    CONSTRAINT fk_trade_return_reason_decision FOREIGN KEY (decision_id)
        REFERENCES marketing_trade_draft_decision(decision_id),
    CONSTRAINT ck_trade_return_reason_not_empty CHECK (CHAR_LENGTH(TRIM(reason)) > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
