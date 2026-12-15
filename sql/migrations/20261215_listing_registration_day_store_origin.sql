-- 北京日归属与操作门店分别冻结；不复用即时旧表，也不对古早房源回填。
CREATE TABLE IF NOT EXISTS listing_registration_day_store_origin (
    listing_id BIGINT PRIMARY KEY,
    listing_version BIGINT NOT NULL,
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
    command_id VARCHAR(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL,
    command_hash BINARY(32) NOT NULL,
    ingress_body_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    receipt_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    verified_at_epoch BIGINT NOT NULL,
    CONSTRAINT fk_listing_registration_day_origin_listing FOREIGN KEY (listing_id) REFERENCES listing_info(id),
    CONSTRAINT chk_listing_registration_day_origin_id CHECK (listing_version=0 AND company_id>0 AND actor_user_id>0
        AND broker_id>0 AND attributed_membership_id>0 AND attributed_store_org_id>0 AND attributed_store_business_id>0
        AND attributed_mapping_version>0 AND current_membership_id>0 AND current_store_org_id>0
        AND current_store_business_id>0 AND current_mapping_version>0 AND verified_at_epoch>0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
