-- 仅保留新建买方档案的已签负责起点，不从当前档案追补历史。
CREATE TABLE IF NOT EXISTS customer_profile_creation_origin (
    profile_id BIGINT NOT NULL,
    company_id BIGINT NOT NULL,
    actor_user_id BIGINT NOT NULL,
    responsible_broker_id BIGINT NOT NULL,
    initial_identity_revision BIGINT NOT NULL,
    created_ms BIGINT NOT NULL,
    ingress_binding_sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    signed_scope_sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    PRIMARY KEY (profile_id),
    CONSTRAINT fk_customer_profile_creation_origin FOREIGN KEY (profile_id) REFERENCES customer_profile(id),
    CONSTRAINT chk_customer_profile_creation_origin CHECK (profile_id>0 AND company_id>0 AND actor_user_id>0
        AND responsible_broker_id>0 AND initial_identity_revision>=0 AND created_ms>0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
