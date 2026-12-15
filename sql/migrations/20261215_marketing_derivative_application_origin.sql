-- 仅记录精确提交首次成功时的签名主体范围；不回填旧资料。
CREATE TABLE IF NOT EXISTS marketing_derivative_application_origin (
    application_id VARCHAR(36) NOT NULL PRIMARY KEY,
    requester_id BIGINT NOT NULL,
    company_id BIGINT NOT NULL,
    org_store_id BIGINT NOT NULL,
    KEY idx_derivative_origin_scope (requester_id,company_id,org_store_id,application_id),
    CONSTRAINT fk_derivative_origin_application FOREIGN KEY (application_id) REFERENCES marketing_derivative_application(application_id),
    CONSTRAINT ck_derivative_origin_scope CHECK (requester_id>0 AND company_id>0 AND org_store_id>0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
