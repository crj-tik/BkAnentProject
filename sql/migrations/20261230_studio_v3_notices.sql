-- 通知账不保存授权凭证、对话正文、领域数据；只存原工作与业务事实的版本指针。
CREATE TABLE IF NOT EXISTS studio_v3_notice (
    seq_id BIGINT AUTO_INCREMENT PRIMARY KEY,
    owner_id VARCHAR(64) NOT NULL, conversation_id VARCHAR(80) NOT NULL,
    work_id VARCHAR(64) NOT NULL, run_id VARCHAR(128) NOT NULL, source_key VARCHAR(200) NOT NULL,
    event_id CHAR(64) NOT NULL, source_version BIGINT NOT NULL, shape_hash CHAR(64) NOT NULL, created_at_ms BIGINT NOT NULL,
    UNIQUE KEY uk_sv3_notice_source(event_id,source_version),
    KEY idx_sv3_notice_page(owner_id,conversation_id,seq_id),
    CONSTRAINT fk_sv3_notice_c FOREIGN KEY(owner_id,conversation_id) REFERENCES studio_v3_conversation(owner_id,conversation_id)
);
