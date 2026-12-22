-- 只存交接中的历史权威引用，不改房源、成交、原经办或主位。
CREATE TABLE listing_hr_completed_trade_receipt (
 local_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 listing_id BIGINT NOT NULL,case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,version_no BIGINT NOT NULL,
 target_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,source_ref CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 source_version CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,prepared_id CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 effect_id CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
 PRIMARY KEY(local_ref),UNIQUE(case_ref,version_no,listing_id),UNIQUE(prepared_id),UNIQUE(effect_id),
 FOREIGN KEY(listing_id) REFERENCES listing_info(id), CHECK(version_no>0)
) ENGINE=InnoDB;
