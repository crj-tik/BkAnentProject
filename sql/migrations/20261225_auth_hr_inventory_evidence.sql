-- Auth独立留存原命令实际验证过的各域源页。收齐READY仍不是授权；全旧根核完才VERIFIED。
CREATE TABLE IF NOT EXISTS auth_hr_inventory_attempt (
 attempt_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
 case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,version_no BIGINT NOT NULL,
 target_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 target_evidence MEDIUMTEXT CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 command_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 request_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 purpose VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,started_epoch BIGINT NOT NULL,
 customer_capture CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 listing_capture CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 marketing_capture CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 agent_capture CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 next_family INT NOT NULL,next_offset INT NOT NULL,status VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 verified_root CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,verified_epoch BIGINT NULL,active_slot INT NULL,
 last_checked_epoch BIGINT NULL,failure_code VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NULL,
 UNIQUE(case_ref,version_no,purpose,active_slot),
 FOREIGN KEY(case_ref,version_no) REFERENCES auth_hr_review_command(case_ref,version_no),
 KEY ix_ahr_inventory_case(case_ref,version_no,purpose,attempt_id),
 CHECK(version_no>0 AND started_epoch>0 AND next_family>=0 AND next_offset>=0
  AND purpose IN ('SOURCE_RECHECK','PREPARE_RECHECK','FINAL_RECHECK','COMMIT_RECHECK')
  AND status IN ('COLLECTING','READY','VERIFIED','ABANDONED','FAILED')
  AND ((status='ABANDONED' AND active_slot IS NULL)
    OR (status='VERIFIED' AND (active_slot IS NULL OR active_slot=1))
    OR (status IN ('COLLECTING','READY','FAILED') AND active_slot=1))
  AND ((status='VERIFIED' AND verified_root IS NOT NULL AND verified_epoch IS NOT NULL AND verified_epoch>=started_epoch) OR (status<>'VERIFIED' AND verified_root IS NULL AND verified_epoch IS NULL))
  AND ((status='FAILED' AND failure_code IS NOT NULL) OR (status<>'FAILED' AND failure_code IS NULL))
  AND (last_checked_epoch IS NULL OR last_checked_epoch>=started_epoch))
) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS auth_hr_inventory_page (
 attempt_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 family_no INT NOT NULL,page_offset INT NOT NULL,
 verified_epoch BIGINT NOT NULL,source_page MEDIUMTEXT CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 PRIMARY KEY(attempt_id,family_no,page_offset),
 FOREIGN KEY(attempt_id) REFERENCES auth_hr_inventory_attempt(attempt_id),
 CHECK(family_no>=0 AND page_offset>=0 AND verified_epoch>0)
) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS auth_hr_inventory_anchor (
 attempt_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 domain_name VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 verified_epoch BIGINT NOT NULL,anchor_evidence MEDIUMTEXT CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 PRIMARY KEY(attempt_id,domain_name),
 FOREIGN KEY(attempt_id) REFERENCES auth_hr_inventory_attempt(attempt_id),
 CHECK(domain_name IN ('CUSTOMER','LISTING','MARKETING','AGENT') AND verified_epoch>0)
) ENGINE=InnoDB;
