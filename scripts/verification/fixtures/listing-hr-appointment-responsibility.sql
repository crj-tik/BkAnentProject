-- 本案续办责任，绝不改预约创建人/房源权属/原通知历史。
CREATE TABLE listing_hr_appointment_handler (
 appointment_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY, listing_id BIGINT NOT NULL,
 case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, version_no BIGINT NOT NULL,
 target_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, source_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 original_actor BIGINT NOT NULL, original_broker BIGINT NOT NULL, next_actor BIGINT NOT NULL,next_broker BIGINT NOT NULL, original_store BIGINT NOT NULL,
 prepared_id CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,effect_id CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
 FOREIGN KEY(appointment_id) REFERENCES listing_viewing_appointment(appointment_id),
 CHECK(listing_id>0 AND version_no>0 AND original_actor>0 AND original_broker>0 AND next_actor>0 AND next_broker>0 AND original_store>0)
) ENGINE=InnoDB;
