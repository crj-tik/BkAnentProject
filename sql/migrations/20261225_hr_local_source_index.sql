-- 各实际业务域各自本库的原只读盘点索引，不保存业务正文、会话、用户短票或准备/生效回执。
CREATE TABLE IF NOT EXISTS hr_local_source_capture (
 capture_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
 case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,version_no BIGINT NOT NULL,
 domain_name VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 target_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,source_root CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 recorded_epoch BIGINT NOT NULL,anchor_evidence MEDIUMTEXT CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 status VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 KEY ix_hr_local_source_case(case_ref,version_no,capture_id),
 CHECK(version_no>0 AND recorded_epoch>0 AND domain_name IN ('LISTING','MARKETING','AGENT') AND status IN ('BUILDING','SEALED'))
) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS hr_local_source_family (
 capture_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,family_no INT NOT NULL,
 coverage CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,expected_count INT NOT NULL,written_count INT NOT NULL,
 PRIMARY KEY(capture_id,family_no),FOREIGN KEY(capture_id) REFERENCES hr_local_source_capture(capture_id),
 CHECK(family_no>=0 AND expected_count>=0 AND written_count>=0 AND written_count<=expected_count)
) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS hr_local_source_member (
 capture_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,family_no INT NOT NULL,ordinal_no INT NOT NULL,
 opaque_ref CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,version_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 link_listing CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,link_pair CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
 local_kind VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,locators_json VARCHAR(2048) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 PRIMARY KEY(capture_id,family_no,ordinal_no),UNIQUE(capture_id,opaque_ref),
 FOREIGN KEY(capture_id,family_no) REFERENCES hr_local_source_family(capture_id,family_no),
 CHECK(ordinal_no>=0 AND ((link_listing IS NULL AND link_pair IS NULL) OR (link_listing IS NOT NULL AND link_pair IS NOT NULL)))
) ENGINE=InnoDB;
