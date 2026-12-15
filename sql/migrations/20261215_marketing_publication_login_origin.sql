-- 仅记录新 CHECK_LOGIN 的首次可证原等待关联，禁止用历史重放补来源。
CREATE TABLE IF NOT EXISTS marketing_publication_login_origin (
    task_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    message_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    publish_message_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    company_id BIGINT NOT NULL,
    department_id BIGINT NOT NULL,
    actor_user_id BIGINT NOT NULL,
    operation VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    wait_message_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    command_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    PRIMARY KEY (task_id,message_id),
    CONSTRAINT fk_marketing_publication_login_receipt FOREIGN KEY (task_id,message_id)
        REFERENCES marketing_publication_workflow_receipt(task_id,message_id),
    CONSTRAINT fk_marketing_publication_login_origin FOREIGN KEY (task_id,publish_message_id)
        REFERENCES marketing_publication_click_origin(task_id,message_id),
    CONSTRAINT chk_marketing_publication_login_origin CHECK (company_id>0 AND department_id>0 AND actor_user_id>0
       AND operation='marketing.campaign.publish' AND message_id<>publish_message_id AND message_id<>wait_message_id)
);
