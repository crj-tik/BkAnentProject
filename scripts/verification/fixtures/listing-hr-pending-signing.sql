-- 隔离待审跟进指针，不修改原签约/主位。
CREATE TABLE listing_hr_signing_followup (
 signing_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,listing_id BIGINT NOT NULL,
 case_ref CHAR(36) NOT NULL,version_no BIGINT NOT NULL,target_digest CHAR(64) NOT NULL,source_digest CHAR(64) NOT NULL,
 company_id BIGINT NOT NULL,original_store BIGINT NOT NULL,original_actor BIGINT NOT NULL,next_actor BIGINT NOT NULL,next_broker BIGINT NOT NULL,
 prepared_id CHAR(64) NOT NULL,effect_id CHAR(64) NULL,
 FOREIGN KEY(signing_id) REFERENCES listing_signing_registration(signing_id),
 CHECK(listing_id>0 AND version_no>0 AND company_id>0 AND original_store>0 AND original_actor>0 AND next_actor>0 AND next_broker>0 AND original_actor<>next_actor)
) ENGINE=InnoDB;
