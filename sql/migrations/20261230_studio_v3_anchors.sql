-- 仅显式选择形成会话锚。这里不存业务正文、凭证、偏好或候选结果列表。
CREATE TABLE IF NOT EXISTS studio_v3_anchor (
 owner_id VARCHAR(64) NOT NULL,conversation_id VARCHAR(80) NOT NULL,ref_type VARCHAR(64) NOT NULL,ref_id VARCHAR(128) NOT NULL,
 last_version BIGINT NULL,ref_alias VARCHAR(160) NULL,request_id VARCHAR(128) NOT NULL,selected_at_ms BIGINT NOT NULL,
 PRIMARY KEY(owner_id,conversation_id,ref_type,ref_id),
 CONSTRAINT fk_sv3_anchor_c FOREIGN KEY(owner_id,conversation_id) REFERENCES studio_v3_conversation(owner_id,conversation_id)
);
