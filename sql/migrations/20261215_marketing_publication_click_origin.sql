-- 新人工 PUBLISH 原准入，明确区分无尝试的待登入和本指令的真实投递 claim。
CREATE TABLE IF NOT EXISTS marketing_publication_click_origin (
    task_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    message_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    company_id BIGINT NOT NULL,
    department_id BIGINT NOT NULL,
    actor_user_id BIGINT NOT NULL,
    operation VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    command_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    wait_message_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    content_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    content_revision BIGINT NOT NULL,
    content_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    plan_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    plan_version BIGINT NOT NULL,
    snapshot_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    admission_kind VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    attempt_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
    attempt_receipt_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
    PRIMARY KEY (task_id,message_id),
    UNIQUE KEY uk_publication_click_origin_attempt (attempt_id),
    CONSTRAINT fk_publication_click_origin_task FOREIGN KEY (task_id) REFERENCES marketing_publication_workflow(task_id),
    CONSTRAINT fk_publication_click_origin_attempt FOREIGN KEY (attempt_id) REFERENCES marketing_publication_delivery_attempt(attempt_id),
    CONSTRAINT chk_publication_click_origin CHECK (
        company_id>0 AND department_id>0 AND actor_user_id>0 AND content_revision>0 AND plan_version>0
        AND operation='marketing.campaign.publish' AND task_id<>message_id AND wait_message_id<>message_id
        AND ((admission_kind='WAIT_LOGIN' AND attempt_id IS NULL AND attempt_receipt_id IS NULL)
          OR (admission_kind='ATTEMPT_CLAIM' AND attempt_id IS NOT NULL AND attempt_receipt_id IS NOT NULL))
    )
);
