-- 只记新发生的已签咨询状态变更，不回填既有负责人，不替代后台房源复查或客户改派。
CREATE TABLE IF NOT EXISTS customer_inquiry_status_origin (
    inquiry_id BIGINT NOT NULL,
    status_after VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    status_before VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    action_code VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    company_id BIGINT NOT NULL,
    actor_user_id BIGINT NOT NULL,
    responsible_broker_id BIGINT NOT NULL,
    listing_id BIGINT NOT NULL,
    checked_listing_version VARCHAR(255) NOT NULL,
    checked_at DATETIME(6) NOT NULL,
    occurred_ms BIGINT NOT NULL,
    ingress_body_sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    signed_scope_sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    PRIMARY KEY (inquiry_id,status_after),
    CONSTRAINT fk_customer_inquiry_status_origin FOREIGN KEY (inquiry_id) REFERENCES customer_listing_inquiry(id),
    CONSTRAINT chk_customer_inquiry_status_origin CHECK (inquiry_id>0 AND company_id>0 AND actor_user_id>0
        AND responsible_broker_id>0 AND listing_id>0 AND CHAR_LENGTH(checked_listing_version)>0 AND occurred_ms>0
        AND action_code='OWNER_STATUS_UPDATE'
        AND ((status_before='OPEN' AND status_after IN ('FOLLOWING','CLOSED'))
              OR (status_before='FOLLOWING' AND status_after='CLOSED')))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
