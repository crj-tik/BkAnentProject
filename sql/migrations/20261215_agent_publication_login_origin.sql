-- 仅记录新 CHECK_LOGIN 的首次可证原等待关联，禁止用历史重放补来源。
CREATE TABLE IF NOT EXISTS agent_supervised_publication_login_origin (
    run_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    request_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    publish_request_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    company_id BIGINT NOT NULL,
    department_id BIGINT NOT NULL,
    actor_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    operation VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    message_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    wait_message_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    outbound_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    PRIMARY KEY (run_id,request_id),
    CONSTRAINT fk_agent_publication_login_command FOREIGN KEY (run_id,request_id)
        REFERENCES agent_supervised_publication_command(run_id,request_id),
    CONSTRAINT fk_agent_publication_login_origin FOREIGN KEY (run_id,publish_request_id)
        REFERENCES agent_supervised_publication_click_origin(run_id,request_id),
    CONSTRAINT chk_agent_publication_login_origin CHECK (company_id>0 AND department_id>0
       AND operation='marketing.campaign.publish' AND request_id<>publish_request_id AND message_id<>wait_message_id)
);
