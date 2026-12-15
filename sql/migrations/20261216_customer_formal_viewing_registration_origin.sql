-- 只记录新正式实看同一登记事务内已验签的原咨询来源；不回填旧历史、不证明发生时归属。
CREATE TABLE IF NOT EXISTS customer_formal_viewing_registration_origin (
    trip_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    listing_id BIGINT NOT NULL,
    inquiry_id BIGINT NOT NULL,
    inquiry_listing_version VARCHAR(255) NOT NULL,
    inquiry_checked_at DATETIME(6) NOT NULL,
    company_id BIGINT NOT NULL,
    actor_user_id BIGINT NOT NULL,
    broker_id BIGINT NOT NULL,
    recorded_ms BIGINT NOT NULL,
    occurred_claim_ms BIGINT NOT NULL,
    request_digest BINARY(32) NOT NULL,
    ingress_body_sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    signed_scope_sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    PRIMARY KEY (trip_id, listing_id),
    CONSTRAINT fk_formal_viewing_registration_origin_item FOREIGN KEY (trip_id,listing_id)
        REFERENCES customer_actual_viewing_item(trip_id,listing_id),
    CONSTRAINT chk_formal_viewing_registration_origin CHECK (listing_id>0 AND inquiry_id>0 AND company_id>0
        AND actor_user_id>0 AND broker_id>0 AND CHAR_LENGTH(inquiry_listing_version)>0
        AND occurred_claim_ms>0 AND recorded_ms>=occurred_claim_ms)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
