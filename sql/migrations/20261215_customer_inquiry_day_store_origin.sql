-- 新建本人咨询独立冻结原业务日和当时办理门店；旧咨询不回填。
CREATE TABLE IF NOT EXISTS customer_inquiry_day_store_origin (
    inquiry_id BIGINT NOT NULL PRIMARY KEY,
    listing_id BIGINT NOT NULL,
    listing_version VARCHAR(19) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    command_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    business_date DATE NOT NULL,
    company_id BIGINT NOT NULL,
    actor_user_id BIGINT NOT NULL,
    broker_id BIGINT NOT NULL,
    attributed_membership_id BIGINT NOT NULL,
    attributed_store_org_id BIGINT NOT NULL,
    attributed_store_business_id BIGINT NOT NULL,
    attributed_mapping_version BIGINT NOT NULL,
    current_membership_id BIGINT NOT NULL,
    current_store_org_id BIGINT NOT NULL,
    current_store_business_id BIGINT NOT NULL,
    current_mapping_version BIGINT NOT NULL,
    command_id VARCHAR(128) NOT NULL,
    operation_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    ingress_body_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    receipt_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    verified_at_epoch BIGINT NOT NULL,
    CONSTRAINT fk_customer_inquiry_day_origin FOREIGN KEY (inquiry_id) REFERENCES customer_listing_inquiry(id),
    CONSTRAINT chk_customer_inquiry_day_origin CHECK (listing_id>0 AND company_id>0 AND actor_user_id>0 AND broker_id>0
        AND attributed_membership_id>0 AND attributed_store_org_id>0 AND attributed_store_business_id>0
        AND attributed_mapping_version>0 AND current_membership_id>0 AND current_store_org_id>0
        AND current_store_business_id>0 AND current_mapping_version>0 AND verified_at_epoch>0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
