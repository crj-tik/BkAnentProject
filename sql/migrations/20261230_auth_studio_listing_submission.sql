-- 只记录真实父运行已派生的单一房源命令；无用户、角色、权限种子，不存凭据。
USE bk_auth;
CREATE TABLE IF NOT EXISTS auth_studio_listing_submission (
    actor_id BIGINT NOT NULL,
    run_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    work_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    ingress_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    command_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    PRIMARY KEY(actor_id,run_id),
    CONSTRAINT uk_auth_studio_listing_work UNIQUE(actor_id,work_id),
    CONSTRAINT fk_auth_studio_listing_parent FOREIGN KEY(ingress_hash)
        REFERENCES auth_authorization_execution_binding(ingress_request_hash)
) ENGINE=InnoDB;
