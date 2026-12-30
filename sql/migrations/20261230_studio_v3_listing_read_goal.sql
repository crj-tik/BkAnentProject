-- 明确的只读工作目标与此轮管理态查询回执，不能据此办理业务或读取其他用户的数据。
CREATE TABLE IF NOT EXISTS studio_v3_listing_read_goal (
 owner_id VARCHAR(64) NOT NULL,conversation_id VARCHAR(80) NOT NULL,request_id VARCHAR(128) NOT NULL,
 work_id VARCHAR(64) NOT NULL,run_id VARCHAR(128) NOT NULL,facts_json LONGTEXT NOT NULL,
 PRIMARY KEY(owner_id,work_id,run_id),
 CONSTRAINT fk_sv3_listing_goal_req FOREIGN KEY(owner_id,conversation_id,request_id) REFERENCES studio_v3_receipt(owner_id,conversation_id,request_id)
);
