SET MODE MySQL;

CREATE TABLE agent_supervised_draft_workflow (
    run_id VARCHAR(128) PRIMARY KEY,
    actor_id VARCHAR(64) NOT NULL,
    session_id VARCHAR(128) NOT NULL,
    state_json MEDIUMTEXT NOT NULL,
    active_request_id VARCHAR(128),
    approval_id VARCHAR(128) UNIQUE,
    approval_expires_ms BIGINT,
    lease_token CHAR(36),
    lease_until_ms BIGINT NOT NULL DEFAULT 0,
    updated_ms BIGINT NOT NULL
);

CREATE TABLE agent_supervised_draft_command (
    run_id VARCHAR(128) NOT NULL REFERENCES agent_supervised_draft_workflow(run_id),
    request_id VARCHAR(128) NOT NULL,
    input_hash CHAR(64) NOT NULL,
    required_operation VARCHAR(96) NOT NULL,
    result_json MEDIUMTEXT,
    PRIMARY KEY (run_id, request_id)
);

CREATE TABLE agent_supervised_draft_exchange (
    run_id VARCHAR(128) NOT NULL,
    request_id VARCHAR(128) NOT NULL,
    message_id VARCHAR(128) NOT NULL,
    sdk_task_id CHAR(36) NOT NULL,
    request_json MEDIUMTEXT NOT NULL,
    result_json MEDIUMTEXT NOT NULL,
    observed_ms BIGINT NOT NULL,
    PRIMARY KEY (run_id, message_id),
    FOREIGN KEY (run_id, request_id) REFERENCES agent_supervised_draft_command(run_id, request_id)
);

-- 仅 Agent 原命令准入使用；本地夹具与受管迁移使用同一确切关联。
CREATE TABLE agent_supervised_draft_command_origin (
    run_id VARCHAR(128) NOT NULL,
    request_id VARCHAR(128) NOT NULL,
    actor_id VARCHAR(64) NOT NULL,
    company_id BIGINT NOT NULL,
    department_id BIGINT NOT NULL,
    permission_revision BIGINT NOT NULL,
    credential_epoch BIGINT NOT NULL,
    admitted_ms BIGINT NOT NULL,
    PRIMARY KEY (run_id,request_id),
    FOREIGN KEY (run_id,request_id) REFERENCES agent_supervised_draft_command(run_id,request_id) ON DELETE CASCADE,
    CHECK (company_id>0 AND department_id>0 AND permission_revision>0 AND credential_epoch>=0 AND admitted_ms>0)
);
