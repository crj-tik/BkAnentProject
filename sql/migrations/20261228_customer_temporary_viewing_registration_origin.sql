-- 记录新临客逐套实看同一事务内的准确登记签名；不回填旧历史，不从现行门店猜原归属。
CREATE TABLE IF NOT EXISTS customer_temporary_viewing_registration_origin (
    trip_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    listing_id BIGINT NOT NULL,
    temporary_buyer_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    company_id BIGINT NOT NULL,
    actor_user_id BIGINT NOT NULL,
    broker_id BIGINT NOT NULL,
    listing_version BIGINT NOT NULL,
    occurred_ms BIGINT NOT NULL,
    recorded_ms BIGINT NOT NULL,
    request_digest BINARY(32) NOT NULL,
    ingress_body_sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    signed_scope_sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    PRIMARY KEY(trip_id,listing_id),
    CONSTRAINT fk_temp_view_registration_origin_item FOREIGN KEY(trip_id,listing_id)
        REFERENCES customer_temporary_actual_viewing_item(trip_id,listing_id),
    CONSTRAINT ck_temp_view_registration_origin CHECK(listing_id>0 AND company_id>0 AND actor_user_id>0
        AND broker_id>0 AND listing_version>=0 AND occurred_ms>0 AND recorded_ms>=occurred_ms)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
