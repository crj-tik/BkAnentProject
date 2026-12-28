-- 仅真实受权报告请求登记原月范围，不保存用户短票或任何密钥。
CREATE TABLE IF NOT EXISTS listing_sales_report_projection (
 projection_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
 scope_key CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 performance_month CHAR(7) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 scope_kind VARCHAR(16) NOT NULL,
 company_id BIGINT NOT NULL,
 owner_actor BIGINT NOT NULL,
 store_org BIGINT,
 store_business BIGINT,
 registered_ms BIGINT NOT NULL,
 UNIQUE KEY uq_listing_sales_projection_scope(scope_key,performance_month),
 CONSTRAINT chk_listing_sales_projection_scope CHECK(company_id>0 AND
   ((scope_kind='PERSONAL' AND owner_actor>0 AND store_org IS NOT NULL AND store_business IS NOT NULL AND store_org>0 AND store_business>0) OR
    (scope_kind='STORE' AND owner_actor=0 AND store_org IS NOT NULL AND store_business IS NOT NULL AND store_org>0 AND store_business>0) OR
    (scope_kind='COMPANY' AND owner_actor=0 AND store_org IS NULL AND store_business IS NULL)))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
