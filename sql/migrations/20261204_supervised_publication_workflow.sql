CREATE TABLE IF NOT EXISTS agent_supervised_publication_workflow (
    run_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    actor_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    department_id BIGINT NOT NULL,
    session_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    state_json MEDIUMTEXT NOT NULL,
    active_request_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NULL,
    lease_token CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
    lease_until_ms BIGINT NOT NULL DEFAULT 0
);

CREATE TABLE IF NOT EXISTS agent_supervised_publication_command (
    run_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    request_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    input_hash CHAR(64) NOT NULL,
    outbound_json MEDIUMTEXT NOT NULL,
    response_json MEDIUMTEXT NULL,
    PRIMARY KEY (run_id, request_id),
    CONSTRAINT fk_supervised_publication_command FOREIGN KEY (run_id)
        REFERENCES agent_supervised_publication_workflow (run_id)
);
