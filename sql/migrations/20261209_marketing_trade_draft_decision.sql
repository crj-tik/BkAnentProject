-- Internal text decision only; not consumable as a publication credential.
CREATE TABLE IF NOT EXISTS marketing_trade_draft_decision (
    decision_id CHAR(40) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    review_id CHAR(40) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    actor_user_id BIGINT NOT NULL,
    request_id VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    request_hash BINARY(32) NOT NULL,
    outcome VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    observed_ms BIGINT NOT NULL,
    decided_ms BIGINT NOT NULL,
    CONSTRAINT uq_trade_decision_review UNIQUE (review_id),
    CONSTRAINT uq_trade_decision_request UNIQUE (actor_user_id,request_id),
    CONSTRAINT fk_trade_decision_review FOREIGN KEY (review_id) REFERENCES marketing_trade_draft_review(review_id),
    CONSTRAINT ck_trade_decision_outcome CHECK (outcome IN ('APPROVE_INTERNAL','REQUEST_CHANGES'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
