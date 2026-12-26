-- 原案每个域已验技术页的只追加记录。旧冻结、用户动作、整域回执不改；不提供授权或业务写能力。
CREATE TABLE IF NOT EXISTS marketing_hr_case_batch_progress (
 case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 version_no BIGINT NOT NULL,
 domain_name VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 effect_name VARCHAR(20) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 page_sequence INT NOT NULL,
 family_name VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 page_offset INT NOT NULL,
 page_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 approval_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 receipt_id CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 partial_ref CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
 request_evidence MEDIUMTEXT NULL,
 domain_evidence MEDIUMTEXT NULL,
 verified_epoch BIGINT NULL,
 PRIMARY KEY(case_ref,version_no,domain_name,effect_name,page_sequence),
 UNIQUE(domain_name,effect_name,receipt_id),
 FOREIGN KEY(case_ref,version_no) REFERENCES marketing_hr_case_version(case_ref,version_no),
 CHECK(version_no>0 AND page_sequence>=0 AND page_offset>=0
   AND domain_name IN ('CUSTOMER','LISTING','MARKETING','AGENT')
   AND effect_name IN ('PREPARED_NO_EFFECT','EFFECTIVE')),
 CHECK((partial_ref IS NULL AND request_evidence IS NULL AND domain_evidence IS NULL AND verified_epoch IS NULL)
    OR (partial_ref IS NOT NULL AND request_evidence IS NOT NULL AND domain_evidence IS NOT NULL AND verified_epoch>0))
) ENGINE=InnoDB;
