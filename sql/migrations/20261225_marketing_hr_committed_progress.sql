-- 真中央已经ACTIVATE的原工作逐页恢复，只在实际末页收到本域原效果后收敛中央四域回执。
CREATE TABLE IF NOT EXISTS marketing_hr_case_committed_progress (
 case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,version_no BIGINT NOT NULL,
 domain_name VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,page_sequence BIGINT NOT NULL,
 family_name VARCHAR(48) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,page_offset INT NOT NULL,
 page_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,partial_ref CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 final_attempt CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,local_effect CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 domain_effect CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,request_evidence MEDIUMTEXT NOT NULL,
 domain_evidence MEDIUMTEXT NOT NULL,verified_epoch BIGINT NOT NULL,
 PRIMARY KEY(case_ref,version_no,domain_name,page_sequence),UNIQUE(case_ref,version_no,domain_name,family_name,page_offset),
 FOREIGN KEY(case_ref,version_no) REFERENCES marketing_hr_case_version(case_ref,version_no),
 CHECK(version_no>0 AND page_sequence>=0 AND page_offset>=0 AND verified_epoch>0
       AND domain_name IN ('CUSTOMER','LISTING','MARKETING','AGENT'))
) ENGINE=InnoDB;
