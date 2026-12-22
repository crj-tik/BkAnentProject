-- 4.7 的版本化受管存储。只创建空表，不安装触发器、过程、授权或历史补录，不启用业务能力。
CREATE TABLE IF NOT EXISTS agent_hr_draft_original_scope (
  run_id VARCHAR(128) NOT NULL, request_id VARCHAR(128) NOT NULL, actor_id VARCHAR(64) NOT NULL,
  company_id BIGINT NOT NULL, original_store BIGINT NOT NULL, original_broker BIGINT NOT NULL,
  admission_hash CHAR(64) NOT NULL, root_hash CHAR(64) NOT NULL, listing_id BIGINT NOT NULL,
  PRIMARY KEY(run_id,request_id), CHECK(company_id>0 AND original_store>0 AND original_broker>0 AND listing_id>0)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS agent_hr_business_domain_state (
  case_ref VARCHAR(36) NOT NULL, version_no BIGINT NOT NULL, target_digest CHAR(64) NOT NULL, source_digest CHAR(64) NOT NULL,
  approved_digest CHAR(64) NOT NULL, receiver_user BIGINT NOT NULL, receiver_broker BIGINT NOT NULL, original_store BIGINT NOT NULL,
  prepared_receipt CHAR(64) NOT NULL, prepared_at_ms BIGINT NOT NULL, effect_receipt CHAR(64) NULL,
  PRIMARY KEY(case_ref,version_no), UNIQUE(prepared_receipt), CHECK(version_no>0 AND receiver_user>0 AND receiver_broker>0 AND original_store>0 AND prepared_at_ms>0)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS agent_hr_business_domain_items (
  case_ref VARCHAR(36) NOT NULL, version_no BIGINT NOT NULL, family VARCHAR(32) NOT NULL,
  original_run VARCHAR(128) NOT NULL, original_request VARCHAR(128) NOT NULL,
  item_ref CHAR(64) NOT NULL, item_version CHAR(64) NOT NULL, plan_deadline_ms BIGINT NULL, login_deadline_ms BIGINT NULL,
  PRIMARY KEY(original_run,family), UNIQUE(case_ref,version_no,item_ref),
  FOREIGN KEY(case_ref,version_no) REFERENCES agent_hr_business_domain_state(case_ref,version_no),
  CHECK(family IN ('AGENT_WAIT_LOGIN','AGENT_UNKNOWN_RESULT','AGENT_RECOVERY_AND_OTHER_WORK'))
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS agent_hr_scope_actor_lock (actor_id BIGINT NOT NULL PRIMARY KEY) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS agent_hr_scope_admission (
 kind VARCHAR(40) NOT NULL, entry_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,actor_id BIGINT NOT NULL,
 company_id BIGINT NOT NULL,original_store BIGINT NOT NULL,ingress_digest CHAR(64) NOT NULL,
 PRIMARY KEY(kind,entry_id),KEY ix_agent_hr_scope_actor(actor_id,company_id,original_store),
 CHECK(actor_id>0 AND company_id>0 AND original_store>0)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS agent_hr_scope_reservation (
 actor_id BIGINT NOT NULL,company_id BIGINT NOT NULL,original_store BIGINT NOT NULL,
 case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,version_no BIGINT NOT NULL,
 target_digest CHAR(64) NOT NULL,prepared_digest CHAR(64) NOT NULL,
 PRIMARY KEY(actor_id,company_id,original_store),UNIQUE(case_ref,version_no),
 FOREIGN KEY(actor_id) REFERENCES agent_hr_scope_actor_lock(actor_id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS agent_hr_publication_follow_up (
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
