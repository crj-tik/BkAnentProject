-- 经营报告只存范围键、不可变指标快照及来源变化，不存用户票据及客户资料。
CREATE TABLE IF NOT EXISTS business_sales_report_head (
    scope_key CHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    business_month CHAR(7) NOT NULL,
    scope_kind VARCHAR(16) NOT NULL,
    company_id BIGINT NOT NULL,
    scope_ref BIGINT NOT NULL,
    store_org_id BIGINT NULL,
    store_business_id BIGINT NULL,
    latest_version BIGINT NOT NULL,
    CONSTRAINT ck_sales_report_scope CHECK (scope_kind IN ('PERSONAL','STORE','COMPANY') AND latest_version>=0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
CREATE TABLE IF NOT EXISTS business_sales_report_version (
    scope_key CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    version_no BIGINT NOT NULL,
    report_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL UNIQUE,
    previous_report_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
    calculated_ms BIGINT NOT NULL,
    rule_version INT NOT NULL,
    fact_watermark CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    report_json LONGTEXT NOT NULL,
    source_refs_json LONGTEXT NOT NULL,
    PRIMARY KEY(scope_key,version_no),
    CONSTRAINT fk_sales_report_head FOREIGN KEY(scope_key) REFERENCES business_sales_report_head(scope_key),
    CONSTRAINT ck_sales_report_version CHECK(version_no>0 AND rule_version>0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
CREATE TABLE IF NOT EXISTS business_sales_report_request (
    scope_key CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    actor_id BIGINT NOT NULL,
    request_id VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    result_version BIGINT NOT NULL,
    PRIMARY KEY(scope_key,actor_id,request_id),
    CONSTRAINT fk_sales_report_request_version FOREIGN KEY(scope_key,result_version) REFERENCES business_sales_report_version(scope_key,version_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 自动复核只枚举实际生成报告已绑定的来源投影；不存在任意范围扫描或用户票据。
CREATE TABLE IF NOT EXISTS business_sales_report_refresh (
    scope_key CHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    projection_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL UNIQUE,
    projection_scope_key CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    classification_store_org BIGINT NULL,
    classification_store_business BIGINT NULL,
    next_refresh_ms BIGINT NOT NULL,
    lease_token CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
    lease_until_ms BIGINT NULL,
    last_check_state VARCHAR(24) NOT NULL,
    CONSTRAINT fk_sales_report_refresh_head FOREIGN KEY(scope_key) REFERENCES business_sales_report_head(scope_key),
    CONSTRAINT ck_sales_report_refresh_lease CHECK ((lease_token IS NULL AND lease_until_ms IS NULL) OR
        (lease_token IS NOT NULL AND lease_until_ms IS NOT NULL)),
    INDEX idx_sales_report_refresh_due(next_refresh_ms,scope_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
