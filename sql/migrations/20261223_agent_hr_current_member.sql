-- 已有成员保持原件；后续同一真实原件只追加本次成员，现责任指针只在有效业务提交内更新。
ALTER TABLE agent_hr_business_domain_items
  DROP PRIMARY KEY,
  ADD PRIMARY KEY(case_ref,version_no,original_run,family),
  ADD KEY ix_agent_hr_member_native(original_run,family);

CREATE TABLE IF NOT EXISTS agent_hr_current_member (
  original_run VARCHAR(128) NOT NULL,
  family VARCHAR(32) NOT NULL,
  case_ref VARCHAR(36) NOT NULL,
  version_no BIGINT NOT NULL,
  PRIMARY KEY(original_run,family),
  CONSTRAINT fk_agent_hr_current_member FOREIGN KEY(case_ref,version_no,original_run,family)
    REFERENCES agent_hr_business_domain_items(case_ref,version_no,original_run,family),
  CONSTRAINT ck_agent_hr_current_family CHECK(family='AGENT_RECOVERY_AND_OTHER_WORK')
) ENGINE=InnoDB;
