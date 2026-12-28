-- 经营脱密经验、已交付建议、反馈和观察任务独立原件；不保存逐字稿、会话正文或授权令牌。
CREATE TABLE IF NOT EXISTS business_experience_theme (
 theme_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
 company_id BIGINT NOT NULL, stable_key CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 latest_revision BIGINT NOT NULL, published_revision BIGINT NULL, created_ms BIGINT NOT NULL,
 UNIQUE KEY uq_experience_theme(company_id,stable_key), CHECK(company_id>0 AND latest_revision>=0)
) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS business_experience_revision (
 theme_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, revision_no BIGINT NOT NULL,
 source_key CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL UNIQUE,
 source_ref VARCHAR(160) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 source_version VARCHAR(80) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 source_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 candidate_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 content_json LONGTEXT NOT NULL, availability VARCHAR(24) NOT NULL, created_ms BIGINT NOT NULL,
 PRIMARY KEY(theme_id,revision_no), FOREIGN KEY(theme_id) REFERENCES business_experience_theme(theme_id),
 CHECK(revision_no>0 AND availability IN ('ACTIVE','SUSPENDED','DISABLED','PENDING_REVIEW'))
) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS business_experience_governance (
 event_key CHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
 theme_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, revision_no BIGINT NOT NULL,
 event_kind VARCHAR(32) NOT NULL, actor_id BIGINT NULL, reason_code VARCHAR(64) NOT NULL,
 reviewed_revision BIGINT NULL, event_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 recorded_ms BIGINT NOT NULL,
 FOREIGN KEY(theme_id,revision_no) REFERENCES business_experience_revision(theme_id,revision_no)
) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS business_experience_session (
 session_key CHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
 company_id BIGINT NOT NULL, actor_id BIGINT NOT NULL, session_ref VARCHAR(160) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, last_sequence BIGINT NOT NULL,
 CHECK(company_id>0 AND actor_id>0)
) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS business_experience_window (
 window_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
 session_key CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 business_ref VARCHAR(160) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 active_slot INT NULL, target_rounds INT NOT NULL, observed_rounds INT NOT NULL, extended_flag INT NOT NULL,
 state VARCHAR(24) NOT NULL, end_reason VARCHAR(48) NULL, opened_ms BIGINT NOT NULL, sealed_ms BIGINT NULL,
 UNIQUE KEY uq_experience_active_window(session_key,business_ref,active_slot),
 UNIQUE KEY uq_experience_session_window(session_key,active_slot),
 FOREIGN KEY(session_key) REFERENCES business_experience_session(session_key),
 CHECK(target_rounds IN (3,4) AND observed_rounds>=0 AND observed_rounds<=target_rounds AND extended_flag=target_rounds-3
   AND ((state='OPEN' AND active_slot=1 AND sealed_ms IS NULL) OR
      (state IN ('SEALED','INSUFFICIENT_SAMPLE') AND active_slot IS NULL AND sealed_ms IS NOT NULL)))
) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS business_experience_turn (
 event_key CHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
 session_key CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 message_ref VARCHAR(160) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 event_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 receipt_json LONGTEXT NOT NULL, recorded_ms BIGINT NOT NULL,
 UNIQUE KEY uq_experience_message(session_key,message_ref),
 FOREIGN KEY(session_key) REFERENCES business_experience_session(session_key)
) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS business_experience_question (
 window_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, ordinal_no INT NOT NULL,
 event_key CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 message_ref VARCHAR(160) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 PRIMARY KEY(window_id,ordinal_no), UNIQUE KEY uq_experience_question(window_id,event_key),
 FOREIGN KEY(window_id) REFERENCES business_experience_window(window_id), CHECK(ordinal_no BETWEEN 1 AND 4)
) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS business_experience_delivery (
 delivery_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
 advice_key CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL UNIQUE,
 window_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 theme_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, theme_revision BIGINT NOT NULL,
 advice_ref VARCHAR(160) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 reply_ref VARCHAR(160) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 source_sequence BIGINT NOT NULL, delivery_order INT NOT NULL, delivery_round INT NOT NULL,
 source_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, delivery_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 recorded_ms BIGINT NOT NULL,
 FOREIGN KEY(window_id) REFERENCES business_experience_window(window_id),
 FOREIGN KEY(theme_id,theme_revision) REFERENCES business_experience_revision(theme_id,revision_no),
 UNIQUE KEY uq_experience_delivery_order(window_id,source_sequence,delivery_order),
 CHECK(source_sequence>0 AND delivery_order BETWEEN 1 AND 20 AND delivery_round BETWEEN 0 AND 4)
) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS business_experience_feedback (
 delivery_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, revision_no BIGINT NOT NULL,
 actor_id BIGINT NOT NULL, choice_code VARCHAR(24) NOT NULL, reason_text VARCHAR(500) NULL, recorded_ms BIGINT NOT NULL,
 PRIMARY KEY(delivery_id,revision_no), FOREIGN KEY(delivery_id) REFERENCES business_experience_delivery(delivery_id),
 CHECK(revision_no>0 AND actor_id>0 AND choice_code IN ('HELPFUL','NOT_USEFUL'))
) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS business_experience_feedback_request (
 company_id BIGINT NOT NULL, actor_id BIGINT NOT NULL, request_id VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 delivery_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, payload_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 revision_no BIGINT NOT NULL, PRIMARY KEY(company_id,actor_id,request_id),
 FOREIGN KEY(delivery_id,revision_no) REFERENCES business_experience_feedback(delivery_id,revision_no)
) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS business_experience_analysis_job (
 job_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
 window_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL UNIQUE,
 state VARCHAR(24) NOT NULL, queued_ms BIGINT NOT NULL, cutoff_ms BIGINT NULL,
 input_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL, input_json LONGTEXT NULL,
 attempt_no INT NOT NULL, last_start_ref VARCHAR(160) CHARACTER SET ascii COLLATE ascii_bin NULL, result_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL, result_json LONGTEXT NULL,
 finished_ms BIGINT NULL,
 FOREIGN KEY(window_id) REFERENCES business_experience_window(window_id),
 CHECK(attempt_no>=0 AND state IN ('QUEUED','RUNNING','LOW_RELEVANCE','ANALYZED','DEPENDENCY_FAILED','SOURCE_REVOKED','UNDETERMINED'))
) ENGINE=InnoDB;
