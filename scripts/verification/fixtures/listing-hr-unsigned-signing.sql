-- 仅 4.7 隔离。原草稿、原挂牌、主位和实际新签约提交者各存各的历史。
CREATE TABLE listing_hr_unsigned_signing_handler (
 draft_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,listing_id BIGINT NOT NULL,
 case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,version_no BIGINT NOT NULL,
 target_digest CHAR(64) NOT NULL,company_id BIGINT NOT NULL,original_store BIGINT NOT NULL,original_actor BIGINT NOT NULL,
 original_broker BIGINT NOT NULL,next_actor BIGINT NOT NULL,next_broker BIGINT NOT NULL,source_digest CHAR(64) NOT NULL,
 prepared_id CHAR(64) NOT NULL,effect_id CHAR(64)
) ENGINE=InnoDB;
CREATE TABLE listing_hr_unsigned_signing_submission (
 signing_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
 draft_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL UNIQUE,listing_id BIGINT NOT NULL,
 initial_hold_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 version_no BIGINT NOT NULL,effect_id CHAR(64) NOT NULL,original_actor BIGINT NOT NULL,original_broker BIGINT NOT NULL,
 actual_actor BIGINT NOT NULL,actual_broker BIGINT NOT NULL,company_id BIGINT NOT NULL,original_store BIGINT NOT NULL,receipt_digest CHAR(64) NOT NULL
) ENGINE=InnoDB;
