-- 不含触发器、授权、历史补记或数据变更。只登记真实前向 STORE 写稿及 MQ 首次原尝试证据。
CREATE TABLE IF NOT EXISTS marketing_hr_trade_draft_store_origin (
  draft_id CHAR(40) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, revision_no BIGINT NOT NULL,
  author_user_id BIGINT NOT NULL, author_broker_id BIGINT NOT NULL, company_id BIGINT NOT NULL, store_id BIGINT NOT NULL,
  content_digest BINARY(32) NOT NULL,
  body_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  auth_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  PRIMARY KEY(draft_id,revision_no),
  CONSTRAINT fk_hr_trade_store_origin_revision FOREIGN KEY(draft_id,revision_no) REFERENCES marketing_trade_draft_revision(draft_id,revision),
  CONSTRAINT ck_hr_trade_store_origin_actor CHECK(revision_no>0 AND author_user_id>0 AND author_broker_id>0 AND company_id>0 AND store_id>0)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS marketing_hr_station_mq_origin (
  attempt_id CHAR(36) NOT NULL, receipt_id CHAR(36) NOT NULL,
  task_id VARCHAR(128) NOT NULL, message_id VARCHAR(128) NOT NULL,
  actor_user_id BIGINT NOT NULL, company_id BIGINT NOT NULL, original_store_id BIGINT NOT NULL, original_broker_id BIGINT NOT NULL,
  original_department_id BIGINT NOT NULL, account_id BIGINT NOT NULL, binding_version BIGINT NOT NULL,
  draft_id CHAR(40) NOT NULL, draft_revision BIGINT NOT NULL, draft_digest BINARY(32) NOT NULL,
  plan_id VARCHAR(128) NOT NULL, plan_version BIGINT NOT NULL, snapshot_hash CHAR(64) NOT NULL, payload_hash CHAR(64) NOT NULL,
  source_kind VARCHAR(12) NOT NULL, source_auth_digest CHAR(64) NOT NULL, queue_auth_digest CHAR(64) NOT NULL,
  authorized_until_epoch_s BIGINT NOT NULL, written_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  PRIMARY KEY(attempt_id), CONSTRAINT uk_hr_station_mq_receipt UNIQUE(receipt_id),
  KEY ix_hr_station_mq_owner(actor_user_id,company_id,original_store_id,attempt_id),
  CONSTRAINT fk_hr_station_mq_attempt FOREIGN KEY(attempt_id) REFERENCES marketing_publication_delivery_attempt(attempt_id),
  CONSTRAINT fk_hr_station_mq_store_draft FOREIGN KEY(draft_id,draft_revision)
      REFERENCES marketing_hr_trade_draft_store_origin(draft_id,revision_no),
  CONSTRAINT ck_hr_station_mq_origin CHECK (actor_user_id>0 AND company_id>0 AND original_store_id>0 AND original_broker_id>0
      AND original_department_id>0 AND account_id>0 AND binding_version>0 AND draft_revision>0 AND plan_version=1
      AND authorized_until_epoch_s>0 AND source_kind IN ('CASE_SINGLE','CASE_GROUP'))
) ENGINE=InnoDB DEFAULT CHARACTER SET ascii COLLATE ascii_bin;
