-- 只存同次真实只读盘点的原证、局部句柄和技术进度。未封盘点不供后续执行，旧业务及回执不改。
CREATE TABLE IF NOT EXISTS customer_hr_snapshot_capture (
 capture_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
 case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,version_no BIGINT NOT NULL,
 target_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 case_key CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 source_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 source_issued BIGINT NOT NULL,source_expires BIGINT NOT NULL,
 source_key_id VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 source_signature VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 status VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 CHECK(version_no>0 AND source_issued>0 AND source_expires>source_issued AND status IN ('BUILDING','SEALED')),
 KEY ix_chr_snapshot_case(case_ref,version_no,capture_id)
) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS customer_hr_snapshot_family (
 capture_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 family_name VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 coverage_revision CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 expected_count INT NOT NULL,written_count INT NOT NULL,
 PRIMARY KEY(capture_id,family_name),
 FOREIGN KEY(capture_id) REFERENCES customer_hr_snapshot_capture(capture_id),
 CHECK(expected_count>=0 AND written_count>=0 AND written_count<=expected_count)
) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS customer_hr_snapshot_member (
 capture_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 family_name VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 ordinal_no INT NOT NULL,opaque_ref CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 version_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 resource_kind VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 resource_id BIGINT NOT NULL,profile_id BIGINT NOT NULL,original_broker BIGINT NOT NULL,profile_identity_revision BIGINT NOT NULL,
 PRIMARY KEY(capture_id,family_name,ordinal_no),UNIQUE(capture_id,opaque_ref),
 FOREIGN KEY(capture_id,family_name) REFERENCES customer_hr_snapshot_family(capture_id,family_name),
 CHECK(ordinal_no>=0 AND resource_kind IN ('PROFILE','INQUIRY','PROJECT') AND resource_id>0
       AND profile_id>0 AND original_broker>0 AND profile_identity_revision>=0)
) ENGINE=InnoDB;
