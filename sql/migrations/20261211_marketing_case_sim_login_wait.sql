-- 仅有明确的隔离登录等待才可恢复；未知投递不补写等待。
CREATE TABLE IF NOT EXISTS marketing_case_sim_login_wait (
    attempt_id VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    expires_epoch BIGINT NOT NULL,
    consumed_at TIMESTAMP(6) NULL,
    CONSTRAINT fk_case_sim_login_attempt FOREIGN KEY (attempt_id) REFERENCES marketing_case_first_send_simulation(attempt_id),
    CONSTRAINT ck_case_sim_login_expiry CHECK (expires_epoch > 0)
);
