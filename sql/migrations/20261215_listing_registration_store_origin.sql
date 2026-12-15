-- 新原挂牌才写入；没有旧门店来源的历史保持无行，不能按现门店补写。
CREATE TABLE IF NOT EXISTS listing_registration_store_origin (
    listing_id BIGINT PRIMARY KEY,
    listing_version BIGINT NOT NULL,
    company_id BIGINT NOT NULL,
    actor_user_id BIGINT NOT NULL,
    broker_id BIGINT NOT NULL,
    store_org_id BIGINT NOT NULL,
    store_business_id BIGINT NOT NULL,
    command_id VARCHAR(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL,
    command_hash BINARY(32) NOT NULL,
    ingress_body_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    receipt_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    verified_at_epoch BIGINT NOT NULL,
    CONSTRAINT fk_listing_registration_origin_listing FOREIGN KEY (listing_id) REFERENCES listing_info(id),
    CONSTRAINT chk_listing_registration_origin_id CHECK (listing_version=0 AND company_id>0 AND actor_user_id>0
        AND broker_id>0 AND store_org_id>0 AND store_business_id>0 AND verified_at_epoch>0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
