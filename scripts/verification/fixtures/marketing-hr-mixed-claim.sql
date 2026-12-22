-- 只安装于受管隔离 Linked SAVE 数据库。原私图、稿件和现有单成员回执不变。
CREATE TABLE marketing_hr_mixed_claim(
  case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  version_no BIGINT NOT NULL,
  target_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  source_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  image_uuid CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  content_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  direct_uuid CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
  direct_prepare CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
  direct_effect CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
  image_prepare CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  draft_prepare CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  domain_prepare CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  image_effect CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
  draft_effect CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
  domain_effect CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
  PRIMARY KEY(case_ref,version_no),
  FOREIGN KEY(case_ref,version_no) REFERENCES marketing_hr_case_version(case_ref,version_no),
  CHECK ((direct_uuid IS NULL AND direct_prepare IS NULL AND direct_effect IS NULL)
      OR (direct_uuid IS NOT NULL AND direct_prepare IS NOT NULL
          AND ((domain_effect IS NULL AND direct_effect IS NULL) OR (domain_effect IS NOT NULL AND direct_effect IS NOT NULL)))),
  CHECK ((image_effect IS NULL AND draft_effect IS NULL AND domain_effect IS NULL)
      OR (image_effect IS NOT NULL AND draft_effect IS NOT NULL AND domain_effect IS NOT NULL))
) ENGINE=InnoDB;
