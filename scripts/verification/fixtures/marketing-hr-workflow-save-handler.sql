CREATE TABLE marketing_hr_workflow_save_handler (
 content_id VARCHAR(40) NOT NULL,revision_no BIGINT NOT NULL,case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 case_version BIGINT NOT NULL,target_digest CHAR(64) NOT NULL,source_version CHAR(64) NOT NULL,
 author_user_id BIGINT NOT NULL,receiver_user_id BIGINT NOT NULL,receiver_broker_id BIGINT NOT NULL,original_store BIGINT NOT NULL,
 prepared_receipt CHAR(64) NOT NULL,effective_receipt CHAR(64) NULL,
 PRIMARY KEY(content_id,revision_no),UNIQUE KEY uk_hr_workflow_save_case_member(case_ref,case_version,content_id,revision_no),
 FOREIGN KEY(content_id,revision_no) REFERENCES marketing_workflow_draft_revision(content_id,revision_no),
 FOREIGN KEY(case_ref,case_version) REFERENCES marketing_hr_case_version(case_ref,version_no),
 CHECK(revision_no=1 AND case_version>0 AND author_user_id>0 AND receiver_user_id>0 AND receiver_broker_id>0 AND original_store>0 AND author_user_id<>receiver_user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
