-- 只给本人新建的正式预约存原登记日两店；计划时间、实际实看时间与归属日互不替代。
CREATE TABLE IF NOT EXISTS listing_viewing_appointment_day_store_origin (
    appointment_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
    listing_id BIGINT NOT NULL,
    listing_version BIGINT NOT NULL,
    inquiry_id BIGINT NOT NULL,
    planned_ms BIGINT NOT NULL,
    command_id VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    command_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    customer_evidence_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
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
    operation_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    ingress_body_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    receipt_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    verified_at_epoch BIGINT NOT NULL,
    CONSTRAINT fk_listing_viewing_appt_day_origin FOREIGN KEY (appointment_id) REFERENCES listing_viewing_appointment(appointment_id),
    CONSTRAINT chk_listing_viewing_appt_day_origin CHECK (listing_id>0 AND listing_version>=0 AND inquiry_id>0 AND planned_ms>0
        AND company_id>0 AND actor_user_id>0 AND broker_id>0 AND attributed_membership_id>0
        AND attributed_store_org_id>0 AND attributed_store_business_id>0 AND attributed_mapping_version>0
        AND current_membership_id>0 AND current_store_org_id>0 AND current_store_business_id>0 AND current_mapping_version>0
        AND verified_at_epoch>0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
