-- 仅 4.7 隔离；影响当前经办，不改原签约、审核者和持有主位。
CREATE TABLE listing_hr_returned_signing_handler (
 signing_id CHAR(36) NOT NULL PRIMARY KEY,listing_id BIGINT NOT NULL,case_ref CHAR(36) NOT NULL,version_no BIGINT NOT NULL,
 target_digest CHAR(64) NOT NULL,company_id BIGINT NOT NULL,original_store BIGINT NOT NULL,original_actor BIGINT NOT NULL,original_broker BIGINT NOT NULL,
 next_actor BIGINT NOT NULL,next_broker BIGINT NOT NULL,source_digest CHAR(64) NOT NULL,prepared_id CHAR(64) NOT NULL,effect_id CHAR(64)
) ENGINE=InnoDB;
CREATE TABLE listing_hr_returned_signing_continuation (
 event_id CHAR(36) NOT NULL PRIMARY KEY,signing_id CHAR(36) NOT NULL,case_ref CHAR(36) NOT NULL,version_no BIGINT NOT NULL,
 effect_id CHAR(64) NOT NULL,actual_actor BIGINT NOT NULL,actual_broker BIGINT NOT NULL
) ENGINE=InnoDB;
