-- 仅登记安全确认原命令与原批次；当前授权必须在原批准回调重新签发，不保存用户令牌。
USE bk_auth;
CREATE TABLE IF NOT EXISTS auth_studio_scoped_approval (
    actor_id BIGINT NOT NULL,
    run_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    work_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    session_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    ingress_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    intent_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    approval_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    body_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    original_at BIGINT NOT NULL,
    PRIMARY KEY(actor_id,run_id),
    CONSTRAINT uk_auth_studio_scoped_approval_work UNIQUE(actor_id,work_id),
    CONSTRAINT fk_auth_studio_scoped_approval_parent FOREIGN KEY(ingress_hash)
        REFERENCES auth_authorization_execution_binding(ingress_request_hash)
) ENGINE=InnoDB;
