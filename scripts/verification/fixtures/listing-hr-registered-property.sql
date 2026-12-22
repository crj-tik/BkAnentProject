CREATE TABLE listing_hr_registered_property_handler (
 property_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,listing_id BIGINT NOT NULL,
 case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,version_no BIGINT NOT NULL,
 target_digest CHAR(64) NOT NULL,source_version CHAR(64) NOT NULL,original_actor BIGINT NOT NULL,
 original_store BIGINT NOT NULL,next_actor BIGINT NOT NULL,next_broker BIGINT NOT NULL,prepared_id CHAR(64) NOT NULL,
 effect_id CHAR(64) NULL,PRIMARY KEY(property_ref),UNIQUE KEY uk_hr_registered_house(listing_id),KEY ix_hr_registered_next(next_actor),
 FOREIGN KEY(listing_id) REFERENCES listing_info(id),
 CHECK(version_no>0 AND original_store>0 AND original_actor>0 AND next_actor>0 AND next_broker>0 AND original_actor<>next_actor)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
