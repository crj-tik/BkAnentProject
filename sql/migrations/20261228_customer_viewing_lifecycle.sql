-- 原实看与旧请求永久不重写，追加时间修订及封存说明。
USE bk_customer;

CREATE TABLE IF NOT EXISTS customer_viewing_lifecycle_event (
    event_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
    source_kind VARCHAR(16) NOT NULL,
    trip_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    listing_id BIGINT NOT NULL,
    event_no BIGINT NOT NULL,
    event_kind VARCHAR(24) NOT NULL,
    previous_version BIGINT NOT NULL,
    time_version BIGINT NOT NULL,
    recorded_ms BIGINT NOT NULL,
    event_ms BIGINT NOT NULL,
    previous_occurred_ms BIGINT NOT NULL,
    occurred_ms BIGINT NOT NULL,
    time_basis VARCHAR(40) NULL,
    anomaly_reason VARCHAR(1000) NULL,
    business_count_eligible TINYINT NULL,
    reason VARCHAR(500) NOT NULL,
    actor_user_id BIGINT NOT NULL,
    broker_id BIGINT NOT NULL,
    request_id VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    request_hash BINARY(32) NOT NULL,
    proof_listing_version BIGINT NULL,
    proof_request_id VARCHAR(64) NULL,
    UNIQUE KEY uq_view_lifecycle_sequence(source_kind,trip_id,listing_id,event_no),
    UNIQUE KEY uq_view_lifecycle_request(actor_user_id,request_id),
    CONSTRAINT ck_view_lifecycle_kind CHECK(source_kind IN ('FORMAL','TEMPORARY') AND event_no>0 AND previous_version>=0
      AND ((event_kind='TIME_CORRECTION' AND time_version=previous_version+1 AND occurred_ms<>previous_occurred_ms
            AND proof_request_id IS NOT NULL AND proof_listing_version IS NOT NULL AND proof_listing_version>=0)
           OR (event_kind='PROBLEM_NOTE' AND time_version=previous_version AND occurred_ms=previous_occurred_ms
            AND proof_request_id IS NULL AND proof_listing_version IS NULL))),
    CONSTRAINT ck_view_lifecycle_values CHECK(listing_id>0 AND recorded_ms>0 AND event_ms>0 AND occurred_ms>0 AND previous_occurred_ms>0
      AND actor_user_id>0 AND broker_id>0 AND CHAR_LENGTH(TRIM(reason))>0
      AND (business_count_eligible IS NULL OR business_count_eligible IN (0,1))),
    CONSTRAINT ck_view_lifecycle_class CHECK(event_kind='PROBLEM_NOTE' OR
      (time_basis IS NOT NULL AND business_count_eligible IS NOT NULL
       AND ((time_basis IN ('ON_SALE_AT_CHECK','BEFORE_SIGNING_APPROVAL','SIGNING_APPROVAL_DAY')
              AND business_count_eligible=1 AND anomaly_reason IS NULL)
            OR (time_basis='AFTER_SIGNING_APPROVAL_DAY_ANOMALY' AND business_count_eligible=0
                AND anomaly_reason IS NOT NULL AND CHAR_LENGTH(TRIM(anomaly_reason))>0)))),
    KEY ix_view_lifecycle_effective(source_kind,trip_id,listing_id,event_kind,time_version)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 只投影每个原逐套项最新时间修订，问题备注不参与任何有效事实。
CREATE OR REPLACE VIEW customer_viewing_effective_time AS
 SELECT e.source_kind,e.trip_id,e.listing_id,e.time_version,e.occurred_ms,e.time_basis,e.anomaly_reason,e.business_count_eligible
 FROM customer_viewing_lifecycle_event e
 WHERE e.event_kind='TIME_CORRECTION'
 AND NOT EXISTS (SELECT 1 FROM customer_viewing_lifecycle_event n
     WHERE n.source_kind=e.source_kind AND n.trip_id=e.trip_id AND n.listing_id=e.listing_id
       AND n.event_kind='TIME_CORRECTION' AND n.time_version>e.time_version);
