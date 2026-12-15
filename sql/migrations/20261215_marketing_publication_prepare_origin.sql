-- 只保留新签名 PREPARE 的原准入，不修改或回填历史计划和回执。
CREATE TABLE IF NOT EXISTS marketing_publication_prepare_origin (
    task_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
    message_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    company_id BIGINT NOT NULL,
    department_id BIGINT NOT NULL,
    actor_user_id BIGINT NOT NULL,
    command_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    content_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    content_revision BIGINT NOT NULL,
    content_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    result_message_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    plan_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NULL,
    plan_version BIGINT NULL,
    snapshot_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    CONSTRAINT fk_publication_prepare_origin_receipt FOREIGN KEY (task_id,message_id)
        REFERENCES marketing_publication_workflow_receipt(task_id,message_id),
    CONSTRAINT chk_publication_prepare_origin CHECK (
        task_id=message_id AND company_id>0 AND department_id>0 AND actor_user_id>0 AND content_revision>0
        AND ((plan_id IS NULL AND plan_version IS NULL AND snapshot_hash IS NULL)
          OR (plan_id IS NOT NULL AND plan_version IS NOT NULL AND plan_version>0 AND snapshot_hash IS NOT NULL))
    )
);
