-- 隔离 Agent 原业务准入事实；历史不回填，不包含会话、标题正文、账号或渠道信息。
CREATE TABLE agent_hr_draft_original_scope (
  run_id VARCHAR(128) NOT NULL, request_id VARCHAR(128) NOT NULL, actor_id VARCHAR(64) NOT NULL,
  company_id BIGINT NOT NULL, original_store BIGINT NOT NULL, original_broker BIGINT NOT NULL,
  admission_hash CHAR(64) NOT NULL, root_hash CHAR(64) NOT NULL, listing_id BIGINT NOT NULL,
  PRIMARY KEY(run_id,request_id), CHECK(company_id>0 AND original_store>0 AND original_broker>0 AND listing_id>0)
) ENGINE=InnoDB;
-- 单一域、同一准备及后续效果。它不改变原任务，不是跨域或外发凭据。
CREATE TABLE agent_hr_business_domain_state (
  case_ref VARCHAR(36) NOT NULL, version_no BIGINT NOT NULL, target_digest CHAR(64) NOT NULL, source_digest CHAR(64) NOT NULL,
  approved_digest CHAR(64) NOT NULL, receiver_user BIGINT NOT NULL, receiver_broker BIGINT NOT NULL, original_store BIGINT NOT NULL,
  prepared_receipt CHAR(64) NOT NULL, prepared_at_ms BIGINT NOT NULL, effect_receipt CHAR(64) NULL,
  PRIMARY KEY(case_ref,version_no), UNIQUE(prepared_receipt), CHECK(version_no>0 AND receiver_user>0 AND receiver_broker>0 AND original_store>0 AND prepared_at_ms>0)
) ENGINE=InnoDB;
CREATE TABLE agent_hr_business_domain_items (
  case_ref VARCHAR(36) NOT NULL, version_no BIGINT NOT NULL, family VARCHAR(32) NOT NULL,
  original_run VARCHAR(128) NOT NULL, original_request VARCHAR(128) NOT NULL,
  item_ref CHAR(64) NOT NULL, item_version CHAR(64) NOT NULL, plan_deadline_ms BIGINT NULL, login_deadline_ms BIGINT NULL,
  PRIMARY KEY(original_run,family), UNIQUE(case_ref,version_no,item_ref),
  FOREIGN KEY(case_ref,version_no) REFERENCES agent_hr_business_domain_state(case_ref,version_no),
  CHECK(family IN ('AGENT_WAIT_LOGIN','AGENT_UNKNOWN_RESULT','AGENT_RECOVERY_AND_OTHER_WORK'))
) ENGINE=InnoDB;
