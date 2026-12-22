-- 仅原生隔离试验，保留 HR 发起原件的只登记状态；此处持久留存业务版本和动作。
CREATE TABLE marketing_hr_case_version (
 case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, version_no BIGINT NOT NULL, original_store_id BIGINT NOT NULL,
 manifest_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, manifest MEDIUMTEXT CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 phase VARCHAR(28) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 PRIMARY KEY(case_ref,version_no), FOREIGN KEY(case_ref) REFERENCES marketing_hr_handoff_request(case_ref),
 CHECK(version_no>0 AND original_store_id>0 AND phase IN ('FROZEN','ACCEPTED','APPROVED','REJECTED','STALE','APPLYING','COMPLETE'))
) ENGINE=InnoDB;
CREATE TABLE marketing_hr_case_user_action (
 case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, version_no BIGINT NOT NULL,
 action_name VARCHAR(30) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, actor_id BIGINT NOT NULL,
 request_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, action_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 auth_wire VARCHAR(1024) CHARACTER SET ascii COLLATE ascii_bin NULL,
 PRIMARY KEY(case_ref,version_no,action_name), UNIQUE(case_ref,request_id),
 FOREIGN KEY(case_ref,version_no) REFERENCES marketing_hr_case_version(case_ref,version_no),
 CHECK(actor_id>0 AND action_name IN ('RECIPIENT_ACCEPT','INDEPENDENT_REVIEW','INDEPENDENT_REJECT','REVIEW_REVOKE','ACTIVATE'))
) ENGINE=InnoDB;
CREATE TABLE marketing_hr_case_domain_receipt (
 case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, version_no BIGINT NOT NULL,
 domain_name VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, effect_name VARCHAR(20) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 receipt_id CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 PRIMARY KEY(case_ref,version_no,domain_name,effect_name), UNIQUE(domain_name,effect_name,receipt_id),
 FOREIGN KEY(case_ref,version_no) REFERENCES marketing_hr_case_version(case_ref,version_no),
 CHECK(domain_name IN ('CUSTOMER','LISTING','MARKETING','AGENT') AND effect_name IN ('PREPARED_NO_EFFECT','EFFECTIVE'))
) ENGINE=InnoDB;
