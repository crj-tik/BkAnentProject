-- 只在隔离验证加载。记录跟进责任，不变更原运行、首发/登录确认或对外账号。
CREATE TABLE agent_hr_publication_follow_up (
  original_run VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  original_request VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, case_version BIGINT NOT NULL,
  target_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, item_ref CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  item_version CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, agreement_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  receiver_user BIGINT NOT NULL, receiver_broker BIGINT NOT NULL, original_store BIGINT NOT NULL,
  original_department BIGINT NOT NULL, follow_up_kind VARCHAR(30) NOT NULL,
  plan_deadline_ms BIGINT NOT NULL, old_login_deadline_ms BIGINT NULL,
  PRIMARY KEY(original_run,original_request), UNIQUE(case_ref,case_version,item_ref),
  FOREIGN KEY(original_run,original_request) REFERENCES agent_supervised_publication_command(run_id,request_id),
  CHECK(case_version>0 AND receiver_user>0 AND receiver_broker>0 AND original_store>0 AND original_department>0 AND plan_deadline_ms>0),
  CHECK((follow_up_kind='WAIT_LOGIN_NO_ATTEMPT' AND old_login_deadline_ms>0 AND old_login_deadline_ms<=plan_deadline_ms)
    OR (follow_up_kind='OUTCOME_UNKNOWN' AND old_login_deadline_ms IS NULL))
) ENGINE=InnoDB;
