-- 逐页准备与旧整域父票分开；只有全部真页和最终完整根另经核验才可能产生整域票。
CREATE TABLE IF NOT EXISTS customer_hr_partial_prepare_scope (
 case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,version_no BIGINT NOT NULL,
 target_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,target_evidence MEDIUMTEXT NOT NULL,
 user_request CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,command_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 approved_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,attempt_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 capture_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,source_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 outgoing_id BIGINT NOT NULL,original_store BIGINT NOT NULL,recipient_broker BIGINT NOT NULL,recipient_id BIGINT NOT NULL,
 partial_ref CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,next_family INT NOT NULL,next_offset INT NOT NULL,
 status VARCHAR(20) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,active_slot INT NULL,
 PRIMARY KEY(case_ref,version_no),UNIQUE(outgoing_id,original_store,active_slot),UNIQUE(partial_ref),INDEX idx_customer_hr_partial_recipient(recipient_id,original_store,active_slot),
 CHECK(version_no>0 AND outgoing_id>0 AND original_store>0 AND recipient_broker>0 AND recipient_id>0 AND recipient_id<>outgoing_id AND next_family>=0 AND next_offset>=0
   AND ((status IN ('PREPARING','PAGES_SEALED') AND active_slot=1) OR (status='RELEASED' AND active_slot IS NULL)))
) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS customer_hr_partial_prepare_page (
 case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,version_no BIGINT NOT NULL,
 family_no INT NOT NULL,page_offset INT NOT NULL,page_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 receipt_id CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,item_count INT NOT NULL,
 PRIMARY KEY(case_ref,version_no,family_no,page_offset),UNIQUE(receipt_id),
 FOREIGN KEY(case_ref,version_no) REFERENCES customer_hr_partial_prepare_scope(case_ref,version_no),
 CHECK(family_no>=0 AND page_offset>=0 AND item_count>=0)
) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS customer_hr_partial_prepare_item (
 case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,version_no BIGINT NOT NULL,
 family_no INT NOT NULL,page_offset INT NOT NULL,resource_kind VARCHAR(12) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,resource_id BIGINT NOT NULL,
 profile_id BIGINT NOT NULL,old_broker BIGINT NOT NULL,profile_identity_revision BIGINT NOT NULL,
 item_version CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,active_slot INT NULL,
 PRIMARY KEY(case_ref,version_no,resource_kind,resource_id),UNIQUE(resource_kind,resource_id,active_slot),
 FOREIGN KEY(case_ref,version_no,family_no,page_offset) REFERENCES customer_hr_partial_prepare_page(case_ref,version_no,family_no,page_offset),
 CHECK(resource_kind IN ('PROFILE','INQUIRY','PROJECT') AND resource_id>0 AND profile_id>0 AND old_broker>0
   AND profile_identity_revision>=0 AND (active_slot IS NULL OR active_slot=1))
) ENGINE=InnoDB;
