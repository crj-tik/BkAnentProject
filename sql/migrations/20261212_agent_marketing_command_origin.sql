-- 仅保留新命令准入时的组织证据；旧记录不上补，续租、回执或重放不改原记录。
CREATE TABLE IF NOT EXISTS agent_supervised_draft_command_origin (
    run_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    request_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    actor_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    company_id BIGINT NOT NULL,
    department_id BIGINT NOT NULL,
    permission_revision BIGINT NOT NULL,
    credential_epoch BIGINT NOT NULL,
    admitted_ms BIGINT NOT NULL,
    PRIMARY KEY (run_id,request_id),
    CONSTRAINT fk_asdco_command FOREIGN KEY (run_id,request_id)
        REFERENCES agent_supervised_draft_command (run_id,request_id) ON DELETE CASCADE,
    CONSTRAINT ck_asdco_evidence CHECK (company_id>0 AND department_id>0 AND permission_revision>0
        AND credential_epoch>=0 AND admitted_ms>0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
