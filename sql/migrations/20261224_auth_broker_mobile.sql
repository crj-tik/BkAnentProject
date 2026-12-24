-- 当前经纪手机号归 UCID；只记录真实有权操作，历史未知不回填，解绑释放当前唯一占用。
USE bk_auth;

CREATE TABLE IF NOT EXISTS auth_broker_mobile (
    user_id BIGINT NOT NULL PRIMARY KEY,
    mobile_e164 VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    UNIQUE KEY uk_auth_broker_mobile (mobile_e164),
    CONSTRAINT fk_auth_broker_mobile_user FOREIGN KEY (user_id) REFERENCES user_account(id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS auth_broker_mobile_history (
    event_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
    subject_user_id BIGINT NOT NULL,
    operator_user_id BIGINT NOT NULL,
    operator_revision BIGINT NOT NULL,
    mobile_before VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NULL,
    mobile_after VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NULL,
    effective_at DATETIME(6) NOT NULL,
    KEY idx_auth_broker_mobile_history_subject (subject_user_id,effective_at),
    CONSTRAINT fk_auth_broker_mobile_history_user FOREIGN KEY (subject_user_id) REFERENCES user_account(id)
) ENGINE=InnoDB;
