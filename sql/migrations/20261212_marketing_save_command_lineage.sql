-- 原 SAVE 的鉴权组织与确切受管回执，仅存必要引用；不回填旧命令、不复制正文、会话或凭证。
CREATE TABLE IF NOT EXISTS marketing_workflow_draft_save_lineage (
    task_id VARCHAR(128) NOT NULL,
    request_id VARCHAR(128) NOT NULL,
    owner_user_id BIGINT NOT NULL,
    company_id BIGINT NOT NULL,
    department_id BIGINT NOT NULL,
    run_id VARCHAR(128) NOT NULL,
    continuation_id VARCHAR(128) NULL,
    result_message_id VARCHAR(128) NULL,
    content_id VARCHAR(40) NULL,
    revision_no BIGINT NULL,
    content_hash CHAR(64) NULL,
    PRIMARY KEY (task_id),
    KEY ix_mwdsl_scope (owner_user_id,company_id,department_id,run_id,request_id),
    CONSTRAINT fk_mwdsl_task FOREIGN KEY (task_id) REFERENCES marketing_workflow_draft_task(task_id),
    CONSTRAINT fk_mwdsl_result FOREIGN KEY (task_id,continuation_id)
        REFERENCES marketing_workflow_draft_receipt(task_id,request_message_id),
    CONSTRAINT fk_mwdsl_revision FOREIGN KEY (content_id,revision_no)
        REFERENCES marketing_workflow_draft_revision(content_id,revision_no),
    CONSTRAINT ck_mwdsl_org CHECK (owner_user_id>0 AND company_id>0 AND department_id>0),
    CONSTRAINT ck_mwdsl_terminal CHECK ((continuation_id IS NULL AND result_message_id IS NULL
        AND content_id IS NULL AND revision_no IS NULL AND content_hash IS NULL)
        OR (continuation_id IS NOT NULL AND result_message_id IS NOT NULL AND content_id IS NOT NULL
            AND revision_no IS NOT NULL AND revision_no>0 AND content_hash IS NOT NULL))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
