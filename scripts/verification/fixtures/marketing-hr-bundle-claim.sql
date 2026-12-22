-- 默认只由现有 HR 回环 runner 安装。保留旧 marketing_hr_mixed_claim v1 整版原收据。
CREATE TABLE marketing_hr_bundle_claim(
 case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 version_no BIGINT NOT NULL,
 target_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 source_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 approved_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 domain_prepare CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 domain_effect CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
 PRIMARY KEY(case_ref,version_no),
 UNIQUE(domain_prepare), UNIQUE(domain_effect),
 FOREIGN KEY(case_ref,version_no) REFERENCES marketing_hr_case_version(case_ref,version_no)
) ENGINE=InnoDB;
CREATE TABLE marketing_hr_bundle_member(
 case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 version_no BIGINT NOT NULL,
 member_kind VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 member_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 member_version CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 member_prepare CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 member_effect CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
 PRIMARY KEY(case_ref,version_no,member_kind,member_id),
 UNIQUE(member_prepare), UNIQUE(member_effect),
 CHECK(member_kind IN ('PRIVATE_PNG','DIRECT_SOURCE','STORE_DRAFT','TRADE_DRAFT')),
 FOREIGN KEY(case_ref,version_no) REFERENCES marketing_hr_bundle_claim(case_ref,version_no)
) ENGINE=InnoDB;
