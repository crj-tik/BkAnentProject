-- 本会话的客户目标只保留明确目标、稳定版本和摘要，不存证件、联系方式或原角色凭证。
CREATE TABLE IF NOT EXISTS studio_v3_customer_goal (
 owner_id VARCHAR(64) NOT NULL, conversation_id VARCHAR(80) NOT NULL, request_id VARCHAR(128) NOT NULL,
 work_id VARCHAR(64) NOT NULL, run_id VARCHAR(128) NOT NULL, goal_kind VARCHAR(32) NOT NULL, facts_json LONGTEXT NOT NULL,
 PRIMARY KEY(owner_id,work_id,run_id),
 CONSTRAINT fk_sv3_customer_goal_req FOREIGN KEY(owner_id,conversation_id,request_id) REFERENCES studio_v3_receipt(owner_id,conversation_id,request_id)
);
