CREATE TABLE marketing_hr_workflow_save_origin (
 task_id VARCHAR(128) NOT NULL,run_id VARCHAR(128) NOT NULL,request_id VARCHAR(128) NOT NULL,
 author_user_id BIGINT NOT NULL,author_broker_id BIGINT NOT NULL,company_id BIGINT NOT NULL,store_org_id BIGINT NOT NULL,
 listing_id BIGINT NOT NULL,initial_request_digest CHAR(64) NOT NULL,initial_authority_digest CHAR(64) NOT NULL,
 continuation_id VARCHAR(128) NULL,continuation_digest CHAR(64) NULL,result_message_id VARCHAR(128) NULL,
 content_id VARCHAR(40) NULL,revision_no BIGINT NULL,content_hash CHAR(64) NULL,finish_authority_digest CHAR(64) NULL,
 PRIMARY KEY(task_id),KEY ix_hr_workflow_save_actor(author_user_id,task_id),UNIQUE KEY uk_hr_workflow_save_content(content_id,revision_no),
 FOREIGN KEY(task_id) REFERENCES marketing_workflow_draft_task(task_id),
 FOREIGN KEY(task_id,continuation_id) REFERENCES marketing_workflow_draft_receipt(task_id,request_message_id),
 FOREIGN KEY(content_id,revision_no) REFERENCES marketing_workflow_draft_revision(content_id,revision_no),
 CHECK(author_user_id>0 AND author_broker_id>0 AND company_id>0 AND store_org_id>0 AND listing_id>0),
 CHECK((continuation_id IS NULL AND continuation_digest IS NULL AND result_message_id IS NULL AND content_id IS NULL
    AND revision_no IS NULL AND content_hash IS NULL AND finish_authority_digest IS NULL) OR
    (continuation_id IS NOT NULL AND continuation_digest IS NOT NULL AND result_message_id IS NOT NULL AND content_id IS NOT NULL
    AND revision_no IS NOT NULL AND revision_no=1 AND content_hash IS NOT NULL AND finish_authority_digest IS NOT NULL))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
