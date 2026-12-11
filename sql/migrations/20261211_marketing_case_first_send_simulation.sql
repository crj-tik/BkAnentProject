-- 隔离渠道回执有独立台账，不进入正式发布尝试、投递或经营统计。
CREATE TABLE IF NOT EXISTS marketing_case_first_send_simulation (
    account_id BIGINT NOT NULL,
    owner_user_id BIGINT NOT NULL,
    draft_id VARCHAR(40) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    request_id VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    decision_id VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    frozen_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    binding_version BIGINT NOT NULL,
    attempt_id VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    outcome VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    recorded_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (account_id,owner_user_id,draft_id),
    CONSTRAINT uk_case_sim_attempt UNIQUE (attempt_id),
    CONSTRAINT uk_case_sim_request UNIQUE (account_id,owner_user_id,request_id),
    CONSTRAINT fk_case_sim_final FOREIGN KEY (decision_id) REFERENCES marketing_case_final_approval(decision_id),
    CONSTRAINT ck_case_sim_outcome CHECK (outcome IN ('SIMULATED','SIMULATION_UNKNOWN'))
);
