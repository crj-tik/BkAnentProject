-- 普通访谈对话原动作收件：在原开台/候选题/启动事务内保存同请求恢复指针，绝不保存模型输出或凭据。
CREATE TABLE IF NOT EXISTS interview_studio_v3_receipt (
 command_key VARCHAR(128) NOT NULL,
 actor_id BIGINT NOT NULL,
 work_id VARCHAR(128) NOT NULL,
 run_id VARCHAR(128) NOT NULL,
 work_session_id VARCHAR(128) NOT NULL,
 command_hash CHAR(64) NOT NULL,
 action VARCHAR(16) NOT NULL,
 case_id BIGINT NULL,
 session_id BIGINT NULL,
 expected_version BIGINT NULL,
 fact_version BIGINT NULL,
 candidate_count INT NULL,
 PRIMARY KEY(command_key),
 CONSTRAINT fk_iv3_receipt_case FOREIGN KEY(case_id) REFERENCES interview_case(id),
 CONSTRAINT fk_iv3_receipt_session FOREIGN KEY(session_id) REFERENCES interview_session(id)
);
