-- 隔离 STORE 真实送审、实际决定、审批落账各存不可更新时间点；不存私会话、正文或审核挑战。
CREATE TABLE marketing_hr_workflow_review_origin(
 review_task_id VARCHAR(128) NOT NULL,step_kind VARCHAR(16) NOT NULL,save_task_id VARCHAR(128) NOT NULL,
 content_id VARCHAR(40) NOT NULL,revision_no BIGINT NOT NULL,content_hash CHAR(64) NOT NULL,
 original_actor BIGINT NOT NULL,company_id BIGINT NOT NULL,original_store BIGINT NOT NULL,original_broker BIGINT NOT NULL,
 request_message_id VARCHAR(128) NOT NULL,receipt_message_id VARCHAR(128) NOT NULL,request_digest CHAR(64) NOT NULL,
 receipt_digest CHAR(64) NOT NULL,authority_digest CHAR(64) NOT NULL,approval_id VARCHAR(128) NULL,
 decision_approval_id VARCHAR(128) NULL,
 original_deadline TIMESTAMP(6) NOT NULL,recorded_at TIMESTAMP(6) NOT NULL,
 PRIMARY KEY(review_task_id,step_kind),UNIQUE(review_task_id,request_message_id),
 FOREIGN KEY(save_task_id) REFERENCES marketing_hr_workflow_save_origin(task_id),
 FOREIGN KEY(content_id,revision_no) REFERENCES marketing_workflow_draft_revision(content_id,revision_no),
 FOREIGN KEY(review_task_id,request_message_id) REFERENCES marketing_workflow_draft_receipt(task_id,request_message_id),
 FOREIGN KEY(approval_id) REFERENCES marketing_workflow_draft_approval(approval_id),
 CHECK(original_actor>0 AND company_id>0 AND original_store>0 AND original_broker>0
       AND (revision_no=1 OR (revision_no=2 AND step_kind='OPEN'))),
 CHECK(recorded_at<original_deadline AND ((step_kind='OPEN' AND approval_id IS NULL AND decision_approval_id IS NULL)
       OR (step_kind='DECISION' AND approval_id IS NULL AND decision_approval_id IS NOT NULL)
       OR (step_kind='APPROVED' AND approval_id IS NOT NULL AND decision_approval_id IS NULL)))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
