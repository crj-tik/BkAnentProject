-- 在会话受理事务冻结普通访谈目标全集，逐项记录原域幂等键；不保存用户凭据或完整会话。
CREATE TABLE IF NOT EXISTS studio_v3_interview_goal (
 owner_id VARCHAR(64) NOT NULL,conversation_id VARCHAR(80) NOT NULL,request_id VARCHAR(128) NOT NULL,
 work_id VARCHAR(64) NOT NULL,run_id VARCHAR(128) NOT NULL,session_id VARCHAR(128) NOT NULL,
 target_no INT NOT NULL,action VARCHAR(16) NOT NULL,command_key VARCHAR(128) NOT NULL,
 target_id BIGINT NULL,expected_version BIGINT NULL,spec_json TEXT NULL,command_hash CHAR(64) NULL,
 PRIMARY KEY(owner_id,work_id,run_id,target_no), UNIQUE KEY uk_sv3_interview_command(command_key),
 CONSTRAINT fk_sv3_interview_req FOREIGN KEY(owner_id,conversation_id,request_id) REFERENCES studio_v3_receipt(owner_id,conversation_id,request_id)
);
