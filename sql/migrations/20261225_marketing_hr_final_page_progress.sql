-- 中央只记录同案已核最终真源页；域末页聚合仍不是ACTIVATE。
CREATE TABLE IF NOT EXISTS marketing_hr_case_final_progress(
 case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,version_no BIGINT NOT NULL,
 domain_name VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,prepared_effect VARCHAR(20) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 page_sequence INT NOT NULL,family_name VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,page_offset INT NOT NULL,
 page_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,partial_ref CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 prepared_attempt CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,final_attempt CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 final_page_proof CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,prepared_receipt CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
 request_evidence MEDIUMTEXT NOT NULL,domain_evidence MEDIUMTEXT NOT NULL,verified_epoch BIGINT NOT NULL,
 PRIMARY KEY(case_ref,version_no,domain_name,page_sequence),UNIQUE(domain_name,final_page_proof),UNIQUE(domain_name,prepared_receipt),
 FOREIGN KEY(case_ref,version_no,domain_name,prepared_effect,page_sequence) REFERENCES marketing_hr_case_batch_progress(case_ref,version_no,domain_name,effect_name,page_sequence),
 CHECK(version_no>0 AND page_sequence>=0 AND page_offset>=0 AND verified_epoch>0
   AND prepared_effect='PREPARED_NO_EFFECT' AND prepared_attempt<>final_attempt)
) ENGINE=InnoDB;
