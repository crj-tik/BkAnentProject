-- Freeze responsibility for new submissions only; never backfill old submissions from today's owner.
USE bk_listing;
SET @review_column_sql = IF((SELECT COUNT(*) FROM information_schema.columns WHERE table_schema='bk_listing'
    AND table_name='listing_application' AND column_name='submitted_owner_user_id')=0,
    'ALTER TABLE listing_application ADD COLUMN submitted_owner_user_id BIGINT NULL', 'SELECT 1');
PREPARE review_column_statement FROM @review_column_sql;
EXECUTE review_column_statement;
DEALLOCATE PREPARE review_column_statement;
SET @review_column_sql = IF((SELECT COUNT(*) FROM information_schema.columns WHERE table_schema='bk_listing'
    AND table_name='listing_application' AND column_name='submitted_broker_id')=0,
    'ALTER TABLE listing_application ADD COLUMN submitted_broker_id BIGINT NULL', 'SELECT 1');
PREPARE review_column_statement FROM @review_column_sql;
EXECUTE review_column_statement;
DEALLOCATE PREPARE review_column_statement;
SET @review_column_sql = IF((SELECT COUNT(*) FROM information_schema.columns WHERE table_schema='bk_listing'
    AND table_name='listing_application' AND column_name='binding_recorded')=0,
    'ALTER TABLE listing_application ADD COLUMN binding_recorded TINYINT NOT NULL DEFAULT 0', 'SELECT 1');
PREPARE review_column_statement FROM @review_column_sql;
EXECUTE review_column_statement;
DEALLOCATE PREPARE review_column_statement;

CREATE TABLE IF NOT EXISTS listing_application_review (
    review_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    application_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    listing_id BIGINT NOT NULL,
    reviewer_user_id BIGINT NOT NULL,
    request_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    request_hash BINARY(32) NOT NULL,
    reviewed_submitted_version BIGINT NOT NULL,
    decision VARCHAR(16) NOT NULL,
    reason VARCHAR(255) NULL,
    decided_at TIMESTAMP(6) NOT NULL,
    application_status VARCHAR(24) NOT NULL,
    listing_status VARCHAR(32) NOT NULL,
    resulting_version BIGINT NOT NULL,
    status_record_id BIGINT NULL,
    index_event_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    PRIMARY KEY (review_id),
    UNIQUE KEY uk_listing_review_application (application_id),
    UNIQUE KEY uk_listing_review_request (reviewer_user_id,request_id),
    CONSTRAINT fk_listing_review_application FOREIGN KEY (application_id) REFERENCES listing_application(application_id),
    CONSTRAINT fk_listing_review_listing FOREIGN KEY (listing_id) REFERENCES listing_info(id),
    CONSTRAINT fk_listing_review_status FOREIGN KEY (status_record_id) REFERENCES listing_status_record(id),
    CONSTRAINT ck_listing_review_decision CHECK (
        (decision='RETURN' AND application_status='RETURNED' AND reason IS NOT NULL AND CHAR_LENGTH(TRIM(reason))>0
         AND status_record_id IS NULL AND index_event_id IS NULL) OR
        (decision='APPROVE' AND application_status='APPROVED' AND listing_status='ON_SALE'
         AND status_record_id IS NOT NULL AND index_event_id IS NOT NULL)
    )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
