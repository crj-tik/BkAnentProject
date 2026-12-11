-- 重发单独追加，原首发结果与未发核实凭据不可相互覆盖。
CREATE TABLE IF NOT EXISTS marketing_case_sim_resend (
    original_attempt_id VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    account_id BIGINT NOT NULL,
    owner_user_id BIGINT NOT NULL,
    request_id VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    attempt_id VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    not_sent_evidence_id VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    verified_epoch BIGINT NOT NULL,
    outcome VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    recorded_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    CONSTRAINT uk_case_sim_resend_attempt UNIQUE (attempt_id),
    CONSTRAINT uk_case_sim_resend_request UNIQUE (account_id,owner_user_id,request_id),
    CONSTRAINT fk_case_sim_resend_original FOREIGN KEY (original_attempt_id) REFERENCES marketing_case_first_send_simulation(attempt_id),
    CONSTRAINT ck_case_sim_resend_outcome CHECK (outcome IN ('SIMULATED','SIMULATION_UNKNOWN'))
);
