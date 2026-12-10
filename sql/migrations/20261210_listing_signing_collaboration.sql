-- 独立协作记录，不关联签约主位或改变已有档案。
CREATE TABLE IF NOT EXISTS listing_signing_collaboration (
    collaboration_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    listing_id BIGINT NOT NULL,
    listing_version BIGINT NOT NULL,
    seller_profile_id BIGINT NOT NULL,
    seller_user_id BIGINT NOT NULL,
    buyer_user_id BIGINT NOT NULL,
    seller_broker_id BIGINT NOT NULL,
    buyer_broker_id BIGINT NOT NULL,
    company_id BIGINT NOT NULL,
    request_id VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    created_ms BIGINT NOT NULL,
    expires_ms BIGINT NOT NULL,
    PRIMARY KEY (collaboration_id),
    UNIQUE KEY uk_listing_sign_collab_request (seller_user_id, request_id),
    CONSTRAINT ck_listing_sign_collab_version CHECK (listing_version >= 0),
    CONSTRAINT ck_listing_sign_collab_parties CHECK (seller_user_id <> buyer_user_id AND seller_broker_id <> buyer_broker_id),
    CONSTRAINT ck_listing_sign_collab_expiry CHECK (created_ms < expires_ms)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
