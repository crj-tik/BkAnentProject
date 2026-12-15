-- 只为原人工 PUBLISH 点击新增来源，不补录历史，也不存渠道凭据。
CREATE TABLE IF NOT EXISTS agent_supervised_publication_click_origin (
    run_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    request_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    company_id BIGINT NOT NULL,
    department_id BIGINT NOT NULL,
    actor_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    operation VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    outbound_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    task_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    message_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    wait_message_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    content_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    content_revision BIGINT NOT NULL,
    content_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    plan_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    plan_version BIGINT NOT NULL,
    snapshot_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    PRIMARY KEY (run_id,request_id),
    UNIQUE KEY uk_agent_publication_click_message (message_id),
    CONSTRAINT fk_agent_publication_click_command FOREIGN KEY (run_id,request_id)
        REFERENCES agent_supervised_publication_command(run_id,request_id),
    CONSTRAINT chk_agent_publication_click_origin CHECK (
        company_id>0 AND department_id>0 AND content_revision>0 AND plan_version>0
        AND operation='marketing.campaign.publish' AND task_id<>message_id AND wait_message_id<>message_id)
);
