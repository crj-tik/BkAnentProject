-- 仅保留已提交的本人创建后核验降级；观察新版不是确认，也不回填历史。
CREATE TABLE IF NOT EXISTS customer_inquiry_verification_origin (
    inquiry_id BIGINT NOT NULL,
    generation BIGINT NOT NULL,
    company_id BIGINT NOT NULL,
    actor_user_id BIGINT NOT NULL,
    responsible_broker_id BIGINT NOT NULL,
    listing_id BIGINT NOT NULL,
    business_status VARCHAR(16) NOT NULL,
    previous_version VARCHAR(255) NOT NULL,
    previous_checked_at DATETIME(6) NOT NULL,
    observed_version VARCHAR(255) NOT NULL,
    verification_request_sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    verification_result_sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    ingress_body_sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    signed_scope_sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    occurred_ms BIGINT NOT NULL,
    PRIMARY KEY (inquiry_id,generation),
    CONSTRAINT fk_customer_inquiry_verification_origin FOREIGN KEY (inquiry_id) REFERENCES customer_listing_inquiry(id),
    CONSTRAINT chk_customer_inquiry_verification_origin CHECK (
        generation>0 AND company_id>0 AND actor_user_id>0 AND responsible_broker_id>0 AND listing_id>0
        AND business_status IN ('OPEN','FOLLOWING') AND occurred_ms>0
        AND CHAR_LENGTH(previous_version)>0 AND CHAR_LENGTH(observed_version)>0
        AND BINARY previous_version <> BINARY observed_version)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
