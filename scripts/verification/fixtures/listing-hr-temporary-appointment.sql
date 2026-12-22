-- 隔离 4.7 临客预约正本及实际办理指针；与正式预约类型各自独立。
CREATE TABLE listing_hr_temporary_appointment_origin (
 appointment_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY, listing_id BIGINT NOT NULL,
 listing_version BIGINT NOT NULL,company_id BIGINT NOT NULL,original_store BIGINT NOT NULL,actor_user_id BIGINT NOT NULL,broker_id BIGINT NOT NULL,
 customer_request VARCHAR(128) NOT NULL,customer_digest CHAR(64) NOT NULL,authorization_digest CHAR(64) NOT NULL,
 ingress_digest CHAR(64) NOT NULL,listing_origin CHAR(64) NOT NULL,
 FOREIGN KEY(appointment_id) REFERENCES listing_temporary_viewing_appointment(appointment_id)
) ENGINE=InnoDB;
CREATE TABLE listing_hr_temporary_appointment_handler (
 appointment_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY, listing_id BIGINT NOT NULL,
 case_ref CHAR(36) NOT NULL, version_no BIGINT NOT NULL,target_digest CHAR(64) NOT NULL,source_digest CHAR(64) NOT NULL,
 original_actor BIGINT NOT NULL,original_broker BIGINT NOT NULL,next_actor BIGINT NOT NULL,next_broker BIGINT NOT NULL,original_store BIGINT NOT NULL,
 prepared_id CHAR(64) NOT NULL,effect_id CHAR(64) NULL, FOREIGN KEY(appointment_id) REFERENCES listing_temporary_viewing_appointment(appointment_id)
) ENGINE=InnoDB;
