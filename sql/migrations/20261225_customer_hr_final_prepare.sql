-- 同案原局部准备之后的独立最终核证页；只记实际无效果的最终根，不代表ACTIVATE。
CREATE TABLE IF NOT EXISTS hr_final_prepare_scope(
 case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,version_no BIGINT NOT NULL,
 domain_name VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,target_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 partial_ref CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,prepared_attempt CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 final_attempt CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,prepared_capture CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 final_capture CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,source_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 approved_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,recipient_broker BIGINT NOT NULL,
 next_family INT NOT NULL,next_offset INT NOT NULL,page_count BIGINT NOT NULL,item_count BIGINT NOT NULL,
 chain_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,prepared_receipt CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
 PRIMARY KEY(case_ref,version_no),UNIQUE(partial_ref),UNIQUE(prepared_receipt),
 FOREIGN KEY(case_ref,version_no) REFERENCES customer_hr_partial_prepare_scope(case_ref,version_no),
 CHECK(version_no>0 AND recipient_broker>0 AND next_family>=0 AND next_offset>=0 AND page_count>=0 AND item_count>=0
   AND domain_name IN ('CUSTOMER','LISTING','MARKETING','AGENT'))
) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS hr_final_prepare_page(
 case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,version_no BIGINT NOT NULL,
 family_no INT NOT NULL,page_offset INT NOT NULL,page_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 original_receipt CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,before_chain CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 after_chain CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,item_count INT NOT NULL,final_receipt CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
 PRIMARY KEY(case_ref,version_no,family_no,page_offset),UNIQUE(after_chain),UNIQUE(final_receipt),
 FOREIGN KEY(case_ref,version_no) REFERENCES hr_final_prepare_scope(case_ref,version_no),
 FOREIGN KEY(case_ref,version_no,family_no,page_offset) REFERENCES customer_hr_partial_prepare_page(case_ref,version_no,family_no,page_offset),
 CHECK(family_no>=0 AND page_offset>=0 AND item_count>=0)
) ENGINE=InnoDB;
