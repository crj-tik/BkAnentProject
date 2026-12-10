-- 只保存同一协作的卖方确认事实，不取得签约主位。
CREATE TABLE IF NOT EXISTS listing_signing_seller_confirmation (
    collaboration_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    collaboration_version BIGINT NOT NULL,
    seller_user_id BIGINT NOT NULL,
    seller_profile_id BIGINT NOT NULL,
    seller_attestation_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    seller_identity_revision BIGINT NOT NULL,
    request_id VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    confirmed_ms BIGINT NOT NULL,
    PRIMARY KEY (collaboration_id),
    UNIQUE KEY uk_listing_sign_seller_request (seller_user_id, request_id),
    CONSTRAINT fk_listing_sign_seller_collab FOREIGN KEY (collaboration_id) REFERENCES listing_signing_collaboration(collaboration_id),
    CONSTRAINT ck_listing_sign_seller_version CHECK (collaboration_version > 0 AND seller_identity_revision >= 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
