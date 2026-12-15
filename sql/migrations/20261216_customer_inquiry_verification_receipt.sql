-- 本人重新核验回执仅向前写，不更改旧历史或过去业务归属。
CREATE TABLE IF NOT EXISTS customer_inquiry_verification_receipt (
    inquiry_id BIGINT NOT NULL, request_key VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    generation_before BIGINT NOT NULL, generation_after BIGINT NOT NULL,
    company_id BIGINT NOT NULL, actor_user_id BIGINT NOT NULL, broker_id BIGINT NOT NULL, listing_id BIGINT NOT NULL,
    previous_version VARCHAR(255) NOT NULL, confirmed_version VARCHAR(255) NOT NULL,
    ingress_sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    scope_sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    listing_request_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, confirmed_ms BIGINT NOT NULL,
    PRIMARY KEY (inquiry_id,actor_user_id,request_key),
    CONSTRAINT uq_customer_inquiry_verification_generation UNIQUE (inquiry_id,generation_after),
    CONSTRAINT fk_customer_inquiry_verification_receipt FOREIGN KEY (inquiry_id) REFERENCES customer_listing_inquiry(id),
    CONSTRAINT chk_customer_inquiry_verification_receipt CHECK (generation_before>0 AND generation_after=generation_before+1
        AND company_id>0 AND actor_user_id>0 AND broker_id>0 AND listing_id>0 AND confirmed_ms>0
        AND CHAR_LENGTH(previous_version)>0 AND CHAR_LENGTH(confirmed_version)>0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
