-- 入站意图发生在分配 Run 之前；重试租约只锁当前请求，不阻塞同会话其他目标。
CREATE TABLE IF NOT EXISTS studio_v3_receipt (
    owner_id VARCHAR(64) NOT NULL, conversation_id VARCHAR(80) NOT NULL, request_id VARCHAR(128) NOT NULL,
    request_hash CHAR(64) NOT NULL, lease_id VARCHAR(64) NOT NULL, expires_ms BIGINT NOT NULL, result_json LONGTEXT,
    PRIMARY KEY(owner_id,conversation_id,request_id),
    CONSTRAINT fk_sv3_receipt_c FOREIGN KEY(owner_id,conversation_id) REFERENCES studio_v3_conversation(owner_id,conversation_id)
);
