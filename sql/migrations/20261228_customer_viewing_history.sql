-- 销售1.5：启用已有历史申请、审计、封存及月报版本账，不改写任何原实看。
USE bk_customer;
ALTER TABLE customer_viewing_lifecycle_event
 DROP CHECK ck_view_lifecycle_kind,
 ADD CONSTRAINT ck_view_lifecycle_kind CHECK(source_kind IN ('FORMAL','TEMPORARY','HISTORY') AND event_no>0 AND previous_version>=0
 AND ((source_kind IN ('FORMAL','TEMPORARY') AND event_kind='TIME_CORRECTION' AND time_version=previous_version+1 AND occurred_ms<>previous_occurred_ms
       AND proof_request_id IS NOT NULL AND proof_listing_version IS NOT NULL AND proof_listing_version>=0)
      OR (event_kind='PROBLEM_NOTE' AND time_version=previous_version AND occurred_ms=previous_occurred_ms
       AND proof_request_id IS NULL AND proof_listing_version IS NULL)));

CREATE TABLE IF NOT EXISTS customer_viewing_history_case (
    case_id CHAR(36) PRIMARY KEY, company_id BIGINT NOT NULL, broker_actor BIGINT NOT NULL, broker_id BIGINT NOT NULL,
    buyer_kind VARCHAR(12) NOT NULL CHECK (buyer_kind IN ('FORMAL','TEMPORARY')), buyer_ref VARCHAR(36) NOT NULL,
    recorded_ms BIGINT NOT NULL, revision_no BIGINT NOT NULL, record_state VARCHAR(15) NOT NULL
        CHECK (record_state IN ('PENDING','RETURNED','SEALED')), sealed_ms BIGINT NULL,
    KEY idx_viewing_history_owner (company_id,broker_actor,broker_id,recorded_ms,case_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
CREATE TABLE IF NOT EXISTS customer_viewing_history_revision (
    case_id CHAR(36) NOT NULL, revision_no BIGINT NOT NULL, business_month CHAR(7) NOT NULL,
    material LONGTEXT NOT NULL, digest CHAR(64) NOT NULL, recorded_ms BIGINT NOT NULL,
    PRIMARY KEY(case_id,revision_no), FOREIGN KEY(case_id) REFERENCES customer_viewing_history_case(case_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
CREATE TABLE IF NOT EXISTS customer_viewing_history_occurrence (
    occurrence_digest CHAR(64) PRIMARY KEY, case_id CHAR(36) NOT NULL,
    FOREIGN KEY(case_id) REFERENCES customer_viewing_history_case(case_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
CREATE TABLE IF NOT EXISTS customer_viewing_history_action (
    actor_id BIGINT NOT NULL, request_id VARCHAR(80) NOT NULL, case_id CHAR(36) NOT NULL,
    command_digest CHAR(64) NOT NULL, response LONGTEXT NOT NULL,
    PRIMARY KEY(actor_id,request_id), FOREIGN KEY(case_id) REFERENCES customer_viewing_history_case(case_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
CREATE TABLE IF NOT EXISTS customer_viewing_history_decision (
    case_id CHAR(36) NOT NULL, revision_no BIGINT NOT NULL, reviewer_id BIGINT NOT NULL,
    reviewer_store_org BIGINT NOT NULL, decided_ms BIGINT NOT NULL, verdict VARCHAR(12) NOT NULL,
    reason VARCHAR(500), signed_evidence_digest CHAR(64) NOT NULL,
    PRIMARY KEY(case_id,revision_no), FOREIGN KEY(case_id,revision_no) REFERENCES customer_viewing_history_revision(case_id,revision_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
CREATE TABLE IF NOT EXISTS customer_viewing_history_sealed_item (
    case_id CHAR(36) NOT NULL, revision_no BIGINT NOT NULL, ordinal_no INT NOT NULL, listing_id BIGINT NOT NULL,
    company_id BIGINT NOT NULL, occurred_store_org BIGINT NOT NULL, business_month CHAR(7) NOT NULL, occurred_ms BIGINT NOT NULL,
    counted_day_class VARCHAR(40) NOT NULL,
    PRIMARY KEY(case_id,ordinal_no), KEY idx_viewing_history_projection (company_id,occurred_store_org,business_month,case_id), FOREIGN KEY(case_id,revision_no) REFERENCES customer_viewing_history_revision(case_id,revision_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
CREATE TABLE IF NOT EXISTS customer_viewing_history_operator_guard (actor_id BIGINT PRIMARY KEY) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
-- 正式/临客原行程与本次改月绑定；原事实仍只读。
CREATE TABLE IF NOT EXISTS customer_viewing_history_month_correction (
    original_kind VARCHAR(12) NOT NULL CHECK (original_kind IN ('FORMAL','TEMPORARY')),
    original_trip_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, case_id CHAR(36) NOT NULL UNIQUE,
    original_recorded_ms BIGINT NOT NULL, original_digest CHAR(64) NOT NULL,
    PRIMARY KEY(original_kind,original_trip_id), FOREIGN KEY(case_id) REFERENCES customer_viewing_history_case(case_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 只保存已有本人月汇总的前后版本；同一审批只追加，不改旧报告。
CREATE TABLE IF NOT EXISTS customer_viewing_history_month_report_version (
  company_id BIGINT NOT NULL, actor_id BIGINT NOT NULL, broker_id BIGINT NOT NULL,
  business_month CHAR(7) NOT NULL, report_version BIGINT NOT NULL,
  source_case_id CHAR(36) NOT NULL, approval_revision BIGINT NOT NULL,
  report_stage VARCHAR(12) NOT NULL CHECK (report_stage IN ('BEFORE','AFTER')),
  calculated_ms BIGINT NOT NULL, eligible_trips BIGINT NOT NULL, eligible_listings BIGINT NOT NULL,
  anomaly_listings BIGINT NOT NULL, unclassified_listings BIGINT NOT NULL,
  PRIMARY KEY(company_id,actor_id,broker_id,business_month,report_version),
  UNIQUE(source_case_id,approval_revision,report_stage),
  FOREIGN KEY(source_case_id,approval_revision) REFERENCES customer_viewing_history_decision(case_id,revision_no),
  CHECK (report_version>0 AND eligible_trips>=0 AND eligible_listings>=eligible_trips
         AND anomaly_listings>=0 AND unclassified_listings>=0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
