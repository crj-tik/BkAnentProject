-- 实际业务决定与经营事件同一事务；历史缺源不推测范围。
CREATE TABLE IF NOT EXISTS listing_sales_event_outbox (
 event_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
 event_kind VARCHAR(32) NOT NULL,
 fact_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 payload TEXT,
 state VARCHAR(24) NOT NULL,
 attempts INT NOT NULL DEFAULT 0,
 next_attempt_ms BIGINT NOT NULL,
 created_ms BIGINT NOT NULL,
 sent_ms BIGINT,
 lease_token CHAR(36) CHARACTER SET ascii COLLATE ascii_bin,
 lease_until_ms BIGINT,
 error_code VARCHAR(40),
 UNIQUE KEY uq_listing_sales_event_fact(event_kind,fact_ref),
 KEY idx_listing_sales_event_pending(state,next_attempt_ms,lease_until_ms),
 CONSTRAINT chk_listing_sales_event_state CHECK (state IN ('PENDING','RETRY_PENDING','SENT','BLOCKED_SOURCE'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
