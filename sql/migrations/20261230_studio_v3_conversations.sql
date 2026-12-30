-- 仅新增 V3 表，不改写执行会话、历史消息、审批或工作台入口。
CREATE TABLE IF NOT EXISTS studio_v3_conversation (
    conversation_id VARCHAR(80) PRIMARY KEY, owner_id VARCHAR(64) NOT NULL,
    creation_request_id VARCHAR(128), creation_hash CHAR(64), title VARCHAR(200) NOT NULL,
    created_at_ms BIGINT NOT NULL, updated_at_ms BIGINT NOT NULL,
    UNIQUE KEY uq_sv3_create (owner_id,creation_request_id),
    UNIQUE KEY uq_sv3_owner_conversation (owner_id,conversation_id),
    KEY idx_sv3_recent (owner_id,updated_at_ms,conversation_id)
);
CREATE TABLE IF NOT EXISTS studio_v3_work_link (
    work_id VARCHAR(64) PRIMARY KEY, owner_id VARCHAR(64) NOT NULL,
    conversation_id VARCHAR(80) NOT NULL, created_at_ms BIGINT NOT NULL,
    link_seq BIGINT NOT NULL AUTO_INCREMENT UNIQUE,
    CONSTRAINT fk_sv3_link_c FOREIGN KEY (owner_id,conversation_id) REFERENCES studio_v3_conversation(owner_id,conversation_id),
    CONSTRAINT fk_sv3_link_w FOREIGN KEY (work_id) REFERENCES studio_work(work_id),
    KEY idx_sv3_work_list(owner_id,conversation_id,created_at_ms,link_seq)
);
CREATE TABLE IF NOT EXISTS studio_v3_message (
    message_id VARCHAR(64) PRIMARY KEY, owner_id VARCHAR(64) NOT NULL, conversation_id VARCHAR(80) NOT NULL,
    request_id VARCHAR(128) NOT NULL, role VARCHAR(16) NOT NULL, content LONGTEXT NOT NULL, created_at_ms BIGINT NOT NULL,
    CONSTRAINT fk_sv3_message_c FOREIGN KEY (owner_id,conversation_id) REFERENCES studio_v3_conversation(owner_id,conversation_id),
    UNIQUE KEY uq_sv3_message_request(owner_id,conversation_id,request_id,role),
    KEY idx_sv3_messages(owner_id,conversation_id,created_at_ms,message_id)
);
-- 老工作一条一会话；已归属新版会话的工作不再补建，重复执行不变更真实来源。
INSERT INTO studio_v3_conversation(conversation_id,owner_id,title,created_at_ms,updated_at_ms)
SELECT CONCAT('legacy:',w.work_id),w.owner_id,w.title,w.created_at_ms,w.updated_at_ms FROM studio_work w
WHERE NOT EXISTS (SELECT 1 FROM studio_v3_work_link l WHERE l.work_id=w.work_id)
AND NOT EXISTS (SELECT 1 FROM studio_v3_conversation c WHERE c.conversation_id=CONCAT('legacy:',w.work_id));
INSERT INTO studio_v3_work_link(work_id,owner_id,conversation_id,created_at_ms)
SELECT w.work_id,w.owner_id,c.conversation_id,w.created_at_ms FROM studio_work w
JOIN studio_v3_conversation c ON c.conversation_id=CONCAT('legacy:',w.work_id) AND c.owner_id=w.owner_id
WHERE NOT EXISTS (SELECT 1 FROM studio_v3_work_link l WHERE l.work_id=w.work_id);
