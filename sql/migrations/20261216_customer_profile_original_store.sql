-- 仅真实新建时记录原店与初始经办，不推断或回填旧档案。
CREATE TABLE IF NOT EXISTS customer_profile_original_store (
    profile_id BIGINT NOT NULL PRIMARY KEY,
    profile_type VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    company_id BIGINT NOT NULL,
    store_org_id BIGINT NOT NULL,
    initial_owner_user_id BIGINT NOT NULL,
    initial_broker_id BIGINT NOT NULL,
    initial_identity_revision BIGINT NOT NULL,
    created_ms BIGINT NOT NULL,
    ingress_binding_sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    signed_scope_sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    CONSTRAINT uq_customer_profile_store_ingress UNIQUE (ingress_binding_sha256),
    CONSTRAINT fk_customer_profile_original_store FOREIGN KEY (profile_id) REFERENCES customer_profile(id),
    CONSTRAINT ck_customer_profile_original_store CHECK (profile_type IN ('CUSTOMER','OWNER') AND company_id>0
        AND store_org_id>0 AND initial_owner_user_id>0 AND initial_broker_id>0 AND initial_identity_revision>=0 AND created_ms>0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
