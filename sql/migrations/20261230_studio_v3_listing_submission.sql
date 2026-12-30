-- 根据首条明确用户指令保留受限送审目标与原申请指针；不保存票据、业主档案或模型原文。
CREATE TABLE IF NOT EXISTS studio_v3_listing_submission (
 owner_id VARCHAR(64) NOT NULL,conversation_id VARCHAR(80) NOT NULL,request_id VARCHAR(128) NOT NULL,
 work_id VARCHAR(64) NOT NULL,run_id VARCHAR(128) NOT NULL,session_id VARCHAR(128) NOT NULL,
 listing_id BIGINT NOT NULL,expected_version BIGINT NOT NULL,command_key VARCHAR(128) NOT NULL,
 application_id VARCHAR(36) NULL,submitted_version BIGINT NULL,
 PRIMARY KEY(owner_id,work_id,run_id), UNIQUE KEY uk_sv3_listing_submit_command(command_key),
 CONSTRAINT fk_sv3_listing_submit_req FOREIGN KEY(owner_id,conversation_id,request_id) REFERENCES studio_v3_receipt(owner_id,conversation_id,request_id)
);
