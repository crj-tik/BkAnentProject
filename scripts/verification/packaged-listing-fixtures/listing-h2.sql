-- 隔离制品启动用最小 H2 表结构，不代替受管 MySQL 迁移。
CREATE TABLE IF NOT EXISTS listing_info (
    id BIGINT NOT NULL AUTO_INCREMENT,
    broker_id BIGINT NULL,
    title VARCHAR(128) NOT NULL,
    address VARCHAR(255) NOT NULL,
    layout VARCHAR(32) NOT NULL,
    area DECIMAL(10, 2) NOT NULL,
    total_price DECIMAL(12, 2) NOT NULL,
    status VARCHAR(32) NOT NULL,
    floor_level VARCHAR(32) NULL,
    decoration VARCHAR(32) NULL,
    school_zone VARCHAR(64) NULL,
    traffic VARCHAR(64) NULL,
    owner_name VARCHAR(64) NULL,
    certificate_no VARCHAR(64) NULL,
    property_certificate_url VARCHAR(255) NULL,
    contract_url VARCHAR(255) NULL,
    image_urls TEXT NULL,
    floor_plan_urls TEXT NULL,
    video_urls TEXT NULL,
    ocr_status VARCHAR(32) NOT NULL DEFAULT 'PENDING',
    verification_status VARCHAR(32) NOT NULL DEFAULT 'PENDING',
    verification_source VARCHAR(64) NULL,
    verification_remark VARCHAR(255) NULL,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    deleted TINYINT NOT NULL DEFAULT 0,
    PRIMARY KEY (id),
    KEY idx_listing_info_broker_id (broker_id),
    KEY idx_listing_info_status (status),
    KEY idx_listing_info_verification_status (verification_status),
    KEY idx_listing_info_certificate_no (certificate_no)
);
CREATE TABLE IF NOT EXISTS listing_asset (
    id BIGINT NOT NULL AUTO_INCREMENT,
    listing_id BIGINT NOT NULL,
    asset_type VARCHAR(32) NOT NULL,
    storage_key VARCHAR(512) NOT NULL,
    visibility VARCHAR(16) NOT NULL,
    sort_order INT NOT NULL DEFAULT 0,
    status VARCHAR(16) NOT NULL,
    created_by BIGINT NOT NULL,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    deleted TINYINT NOT NULL DEFAULT 0,
    PRIMARY KEY (id),
    KEY idx_listing_asset_listing (listing_id, asset_type, deleted, sort_order, id)
);
CREATE TABLE IF NOT EXISTS listing_private_info (
    listing_id BIGINT NOT NULL,
    certificate_no_ciphertext VARBINARY(1024) NULL,
    certificate_key_id VARCHAR(128) NULL,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (listing_id)
);
CREATE TABLE IF NOT EXISTS listing_price_record (
    id BIGINT NOT NULL AUTO_INCREMENT,
    listing_id BIGINT NOT NULL,
    old_price_yuan DECIMAL(16,2) NULL,
    new_price_yuan DECIMAL(16,2) NOT NULL,
    reason VARCHAR(255) NULL,
    operator_user_id BIGINT NOT NULL,
    request_id VARCHAR(128) NOT NULL,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    UNIQUE KEY uk_listing_price_record_idem (listing_id, operator_user_id, request_id),
    KEY idx_listing_price_record_listing (listing_id, created_at, id)
);
CREATE TABLE IF NOT EXISTS listing_status_record (
    id BIGINT NOT NULL AUTO_INCREMENT,
    listing_id BIGINT NOT NULL,
    from_status VARCHAR(32) NULL,
    to_status VARCHAR(32) NOT NULL,
    action VARCHAR(32) NOT NULL,
    reason VARCHAR(255) NULL,
    operator_user_id BIGINT NOT NULL,
    request_id VARCHAR(128) NOT NULL,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    UNIQUE KEY uk_listing_status_record_idem (listing_id, operator_user_id, request_id),
    KEY idx_listing_status_record_listing (listing_id, created_at, id)
);
CREATE TABLE IF NOT EXISTS listing_command_receipt (
    actor_user_id BIGINT NOT NULL,
    operation VARCHAR(64) NOT NULL,
    request_id VARCHAR(128) NOT NULL,
    request_hash BINARY(32) NOT NULL,
    listing_id BIGINT NULL,
    status VARCHAR(16) NOT NULL,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (actor_user_id, operation, request_id)
);
CREATE TABLE IF NOT EXISTS listing_rag_revision (
    listing_id BIGINT NOT NULL PRIMARY KEY,
    revision BIGINT NOT NULL DEFAULT 0,
    tombstone BOOLEAN NOT NULL DEFAULT FALSE,
    content_hash VARCHAR(64) NULL,
    latest_event_id VARCHAR(64) NULL,
    updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6)
);
CREATE TABLE IF NOT EXISTS listing_rag_grant (
    actor_user_id BIGINT NOT NULL,
    resource_id BIGINT NOT NULL,
    operation VARCHAR(32) NOT NULL,
    active BOOLEAN NOT NULL DEFAULT FALSE,
    version BIGINT NOT NULL DEFAULT 1,
    managed_by BIGINT NOT NULL,
    updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (actor_user_id, resource_id, operation),
    KEY listing_rag_grant_resource (resource_id, active)
);
CREATE TABLE IF NOT EXISTS listing_rag_outbox (
    event_id VARCHAR(64) NOT NULL PRIMARY KEY,
    listing_id BIGINT NOT NULL,
    revision BIGINT NOT NULL,
    content_hash VARCHAR(64) NOT NULL,
    payload LONGTEXT NOT NULL,
    state VARCHAR(32) NOT NULL DEFAULT 'PENDING',
    attempts INT NOT NULL DEFAULT 0,
    next_attempt_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    lease_until TIMESTAMP(6) NULL,
    lease_token VARCHAR(64) NULL,
    error_code VARCHAR(64) NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    UNIQUE KEY listing_rag_outbox_revision (listing_id, revision),
    KEY listing_rag_outbox_due (state, next_attempt_at, lease_until)
);
CREATE TABLE IF NOT EXISTS listing_delist_snapshot (
    delist_record_id BIGINT NOT NULL,
    listing_id BIGINT NOT NULL,
    listing_version BIGINT NOT NULL COMMENT 'Version of the ON_SALE facts before delisting',
    owner_customer_id BIGINT NULL COMMENT 'Customer profile, not the responsible platform user',
    title VARCHAR(128) NULL,
    address VARCHAR(255) NULL,
    layout VARCHAR(32) NULL,
    area DECIMAL(10,2) NULL,
    asking_price_yuan DECIMAL(16,2) NULL,
    PRIMARY KEY (delist_record_id),
    UNIQUE KEY uk_listing_delist_version (listing_id, listing_version),
    CONSTRAINT fk_listing_delist_record FOREIGN KEY (delist_record_id) REFERENCES listing_status_record (id)
);
-- 与受管迁移 20261214_listing_relist_incomparable 保持同一事实边界。
CREATE TABLE IF NOT EXISTS listing_application (
    application_id CHAR(36) NOT NULL,
    listing_id BIGINT NOT NULL,
    type VARCHAR(16) NOT NULL,
    submitted_version BIGINT NOT NULL,
    delist_record_id BIGINT NULL,
    snapshot_version BIGINT NULL,
    history_incomparable BOOLEAN NOT NULL DEFAULT FALSE,
    incomparable_delist_record_id BIGINT NULL,
    owner_identity_revision BIGINT NULL,
    actor_user_id BIGINT NOT NULL,
    request_id VARCHAR(128) NOT NULL,
    request_hash BINARY(32) NOT NULL,
    owner_customer_id BIGINT NOT NULL,
    title VARCHAR(128) NOT NULL,
    address VARCHAR(255) NOT NULL,
    layout VARCHAR(32) NOT NULL,
    area DECIMAL(10,2) NOT NULL,
    asking_price_yuan DECIMAL(16,2) NOT NULL,
    submitted_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    status VARCHAR(24) NOT NULL,
    active_listing_id BIGINT GENERATED ALWAYS AS (CASE WHEN status='PENDING' THEN listing_id ELSE NULL END),
    PRIMARY KEY (application_id),
    UNIQUE KEY uk_listing_application_request (actor_user_id, request_id),
    UNIQUE KEY uk_listing_application_pending (active_listing_id),
    CONSTRAINT fk_listing_application_listing FOREIGN KEY (listing_id) REFERENCES listing_info (id),
    CONSTRAINT fk_listing_application_delist FOREIGN KEY (delist_record_id) REFERENCES listing_delist_snapshot (delist_record_id),
    CONSTRAINT fk_listing_application_observed_delist FOREIGN KEY (incomparable_delist_record_id) REFERENCES listing_status_record(id),
    CONSTRAINT ck_listing_application_owner_identity CHECK (owner_identity_revision IS NULL OR owner_identity_revision>=0),
    CONSTRAINT ck_listing_application_baseline CHECK (
        (type='FIRST' AND NOT history_incomparable AND delist_record_id IS NULL
         AND snapshot_version IS NULL AND incomparable_delist_record_id IS NULL) OR
        (type='RELIST' AND NOT history_incomparable AND delist_record_id IS NOT NULL
         AND snapshot_version IS NOT NULL AND incomparable_delist_record_id IS NULL) OR
        (type='RELIST' AND history_incomparable AND delist_record_id IS NULL
         AND snapshot_version IS NULL AND owner_identity_revision IS NOT NULL)
    ),
    CONSTRAINT ck_listing_application_facts CHECK (submitted_version>=0 AND owner_customer_id>0 AND area>0 AND asking_price_yuan>0)
);
CREATE TABLE IF NOT EXISTS listing_application_review (
    review_id CHAR(36) NOT NULL,
    application_id CHAR(36) NOT NULL,
    listing_id BIGINT NOT NULL,
    reviewer_user_id BIGINT NOT NULL,
    request_id VARCHAR(128) NOT NULL,
    request_hash BINARY(32) NOT NULL,
    reviewed_submitted_version BIGINT NOT NULL,
    decision VARCHAR(16) NOT NULL,
    reason VARCHAR(255) NULL,
    decided_at TIMESTAMP(6) NOT NULL,
    application_status VARCHAR(24) NOT NULL,
    listing_status VARCHAR(32) NOT NULL,
    resulting_version BIGINT NOT NULL,
    status_record_id BIGINT NULL,
    index_event_id VARCHAR(64) NULL,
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
);

CREATE TABLE IF NOT EXISTS listing_owner_binding_change (
    id CHAR(36) NOT NULL,
    actor_user_id BIGINT NOT NULL,
    request_id VARCHAR(128) NOT NULL,
    listing_id BIGINT NOT NULL,
    delist_record_id BIGINT NULL,
    incomparable_delist_record_id BIGINT NULL,
    previous_owner_customer_id BIGINT NULL,
    owner_customer_id BIGINT NULL,
    listing_status VARCHAR(32) NOT NULL,
    expected_version BIGINT NOT NULL,
    resulting_version BIGINT NOT NULL,
    decided_at TIMESTAMP(6) NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_listing_owner_change_request (actor_user_id,request_id),
    UNIQUE KEY uk_listing_owner_change_version (listing_id,resulting_version),
    KEY idx_listing_owner_change_cycle (listing_id,delist_record_id,resulting_version),
    CONSTRAINT fk_listing_owner_change_listing FOREIGN KEY (listing_id) REFERENCES listing_info(id),
    CONSTRAINT fk_listing_owner_change_snapshot FOREIGN KEY (delist_record_id) REFERENCES listing_delist_snapshot(delist_record_id),
    CONSTRAINT fk_listing_owner_change_observed_delist FOREIGN KEY (incomparable_delist_record_id) REFERENCES listing_status_record(id),
    CONSTRAINT ck_listing_owner_change_observed_delist CHECK (
        incomparable_delist_record_id IS NULL OR (delist_record_id IS NULL AND listing_status='OFFLINE')
    ),
    CONSTRAINT ck_listing_owner_change_draft CHECK (
        listing_status IN ('PENDING_REVIEW','OFFLINE') AND (delist_record_id IS NULL OR listing_status='OFFLINE')
        AND expected_version>=0 AND resulting_version-1=expected_version
        AND (owner_customer_id IS NULL OR owner_customer_id>0)
    )
);

ALTER TABLE listing_info ADD COLUMN IF NOT EXISTS owner_customer_id BIGINT;
ALTER TABLE listing_info ADD COLUMN IF NOT EXISTS owner_user_id BIGINT;
ALTER TABLE listing_info ADD COLUMN IF NOT EXISTS community_name VARCHAR(128);
ALTER TABLE listing_info ADD COLUMN IF NOT EXISTS district_code VARCHAR(32);
ALTER TABLE listing_info ADD COLUMN IF NOT EXISTS asking_price_yuan DECIMAL(16,2);
ALTER TABLE listing_info ADD COLUMN IF NOT EXISTS version BIGINT NOT NULL DEFAULT 0;
ALTER TABLE listing_info ADD COLUMN IF NOT EXISTS description VARCHAR(4000);
ALTER TABLE listing_application ADD COLUMN IF NOT EXISTS submitted_owner_user_id BIGINT;
ALTER TABLE listing_application ADD COLUMN IF NOT EXISTS submitted_broker_id BIGINT;
ALTER TABLE listing_application ADD COLUMN IF NOT EXISTS binding_recorded TINYINT NOT NULL DEFAULT 0;
-- 只建签约相关表供在售候选反查，不填充签约或过户事实。
CREATE TABLE IF NOT EXISTS listing_signing_draft (
    draft_id CHAR(36) PRIMARY KEY,
    listing_id BIGINT NOT NULL,
    listing_version BIGINT NOT NULL,
    buyer_profile_id BIGINT NOT NULL,
    seller_profile_id BIGINT NOT NULL,
    actor_user_id BIGINT NOT NULL,
    broker_id BIGINT NOT NULL,
    request_id VARCHAR(96) NOT NULL,
    created_ms BIGINT NOT NULL,
    UNIQUE KEY uk_signing_draft_request (actor_user_id,request_id),
    CONSTRAINT fk_signing_draft_listing FOREIGN KEY (listing_id) REFERENCES listing_info(id)
);

CREATE TABLE IF NOT EXISTS listing_signing_registration (
    signing_id CHAR(36) PRIMARY KEY,
    draft_id CHAR(36) NOT NULL,
    initial_hold_id CHAR(36) NOT NULL,
    actor_user_id BIGINT NOT NULL,
    request_id VARCHAR(96) NOT NULL,
    request_hash BINARY(32) NOT NULL,
    signed_at_ms BIGINT NOT NULL,
    declared_price_yuan DECIMAL(16,2) NOT NULL,
    declared_evidence VARCHAR(600) NOT NULL,
    buyer_attestation_id CHAR(36) NOT NULL,
    buyer_identity_revision BIGINT NOT NULL,
    seller_attestation_id CHAR(36) NOT NULL,
    seller_identity_revision BIGINT NOT NULL,
    registered_ms BIGINT NOT NULL,
    status VARCHAR(32) NOT NULL,
    registration_revision BIGINT NOT NULL,
    UNIQUE KEY uk_signing_registration_draft (draft_id),
    UNIQUE KEY uk_signing_registration_request (actor_user_id,request_id),
    CONSTRAINT fk_signing_registration_draft FOREIGN KEY (draft_id) REFERENCES listing_signing_draft(draft_id)
);

CREATE TABLE IF NOT EXISTS listing_signing_primary_hold (
    listing_id BIGINT PRIMARY KEY,
    hold_id CHAR(36) NOT NULL,
    signing_id CHAR(36) NOT NULL,
    held_ms BIGINT NOT NULL,
    UNIQUE KEY uk_signing_primary_hold_id (hold_id),
    UNIQUE KEY uk_signing_primary_deal (signing_id),
    CONSTRAINT fk_signing_primary_listing FOREIGN KEY (listing_id) REFERENCES listing_info(id),
    CONSTRAINT fk_signing_primary_deal FOREIGN KEY (signing_id) REFERENCES listing_signing_registration(signing_id)
);

-- 签约批准与在售状态是不同的事实。
CREATE TABLE IF NOT EXISTS listing_signing_approval (
    approval_id CHAR(36) PRIMARY KEY,
    listing_id BIGINT NOT NULL,
    signing_id CHAR(36) NOT NULL,
    hold_id CHAR(36) NOT NULL,
    actor_user_id BIGINT NOT NULL,
    request_id VARCHAR(96) NOT NULL,
    request_hash BINARY(32) NOT NULL,
    revision_before BIGINT NOT NULL,
    revision_after BIGINT NOT NULL,
    facts_revision BIGINT NOT NULL,
    listing_version BIGINT NOT NULL,
    version_digest BINARY(32) NOT NULL,
    reason VARCHAR(600) NOT NULL,
    approved_ms BIGINT NOT NULL,
    CONSTRAINT uq_listing_signing_approval_req UNIQUE (actor_user_id,request_id),
    CONSTRAINT uq_listing_signing_approval_sign UNIQUE (signing_id),
    CONSTRAINT fk_listing_signing_approval_sign FOREIGN KEY (signing_id) REFERENCES listing_signing_registration(signing_id)
);

-- 提交过户材料不代表办结。
CREATE TABLE IF NOT EXISTS listing_transfer_submission (
    submission_id CHAR(36) PRIMARY KEY,
    listing_id BIGINT NOT NULL,
    signing_id CHAR(36) NOT NULL,
    approval_id CHAR(36) NOT NULL,
    hold_id CHAR(36) NOT NULL,
    signing_revision BIGINT NOT NULL,
    evidence_revision BIGINT NOT NULL,
    actor_user_id BIGINT NOT NULL,
    broker_id BIGINT NOT NULL,
    request_id VARCHAR(96) NOT NULL,
    request_hash BINARY(32) NOT NULL,
    content_digest BINARY(32) NOT NULL,
    reported_transfer_ms BIGINT NOT NULL,
    evidence_note VARCHAR(1200) NOT NULL,
    revision_reason VARCHAR(600) NOT NULL,
    submitted_ms BIGINT NOT NULL,
    CONSTRAINT uq_listing_transfer_submission_req UNIQUE (actor_user_id,request_id),
    CONSTRAINT uq_listing_transfer_submission_rev UNIQUE (signing_id,evidence_revision),
    CONSTRAINT fk_listing_transfer_submission_approval FOREIGN KEY (approval_id) REFERENCES listing_signing_approval(approval_id)
);

-- 只以独立的过户办结记录证明成交。
CREATE TABLE IF NOT EXISTS listing_transfer_completion (
    completion_id CHAR(36) PRIMARY KEY,
    listing_id BIGINT NOT NULL,
    signing_id CHAR(36) NOT NULL,
    approval_id CHAR(36) NOT NULL,
    hold_id CHAR(36) NOT NULL,
    signing_revision BIGINT NOT NULL,
    submission_id CHAR(36) NOT NULL,
    evidence_revision BIGINT NOT NULL,
    content_digest BINARY(32) NOT NULL,
    actor_user_id BIGINT NOT NULL,
    request_id VARCHAR(96) NOT NULL,
    request_hash BINARY(32) NOT NULL,
    reason VARCHAR(600) NOT NULL,
    transferred_ms BIGINT NOT NULL,
    confirmed_ms BIGINT NOT NULL,
    CONSTRAINT uq_listing_transfer_complete_signing UNIQUE (signing_id),
    CONSTRAINT uq_listing_transfer_complete_request UNIQUE (actor_user_id,request_id),
    CONSTRAINT fk_listing_transfer_complete_submission FOREIGN KEY (submission_id) REFERENCES listing_transfer_submission(submission_id)
);

ALTER TABLE listing_application ADD COLUMN IF NOT EXISTS submitted_company_id BIGINT;
CREATE INDEX IF NOT EXISTS idx_listing_application_company_queue ON listing_application(submitted_company_id,status,submitted_at,application_id);

-- Planned viewing and actual viewing have distinct sources and lifecycles.
CREATE TABLE IF NOT EXISTS listing_viewing_appointment (
    appointment_id CHAR(36) PRIMARY KEY,
    listing_id BIGINT NOT NULL,
    listing_version BIGINT NOT NULL,
    inquiry_id BIGINT NOT NULL,
    buyer_id BIGINT NOT NULL,
    actor_user_id BIGINT NOT NULL,
    broker_id BIGINT NOT NULL,
    request_id VARCHAR(96) NOT NULL,
    request_hash BINARY(32) NOT NULL,
    planned_ms BIGINT NOT NULL,
    created_ms BIGINT NOT NULL,
    status VARCHAR(32) NOT NULL,
    CONSTRAINT uq_listing_viewing_appointment_req UNIQUE (actor_user_id,request_id),
    CONSTRAINT fk_listing_viewing_appointment_listing FOREIGN KEY (listing_id) REFERENCES listing_info(id),
    KEY idx_listing_viewing_appointment_planned (listing_id,status,planned_ms,appointment_id)
);

-- A plan for a verified temporary buyer, never a formal inquiry or actual viewing.
CREATE TABLE IF NOT EXISTS listing_temporary_viewing_appointment (
    appointment_id CHAR(36) NOT NULL PRIMARY KEY,
    listing_id BIGINT NOT NULL,
    listing_version BIGINT NOT NULL,
    temporary_buyer_ref CHAR(36) NOT NULL,
    actor_user_id BIGINT NOT NULL,
    broker_id BIGINT NOT NULL,
    request_id VARCHAR(96) NOT NULL,
    request_hash BINARY(32) NOT NULL,
    planned_ms BIGINT NOT NULL,
    created_ms BIGINT NOT NULL,
    status VARCHAR(32) NOT NULL,
    UNIQUE KEY uk_listing_temp_appointment_req (actor_user_id,request_id),
    KEY idx_listing_temp_appointment_date (listing_id,status,planned_ms,appointment_id),
    CONSTRAINT fk_listing_temp_appointment_listing FOREIGN KEY (listing_id) REFERENCES listing_info(id)
);

-- Append-only cancellation receipts; planned appointments remain visible in their original tables.
CREATE TABLE IF NOT EXISTS listing_viewing_appointment_cancellation (
    cancellation_id CHAR(36) NOT NULL PRIMARY KEY,
    source_type VARCHAR(16) NOT NULL,
    appointment_id CHAR(36) NOT NULL,
    listing_id BIGINT NOT NULL,
    actor_user_id BIGINT NOT NULL,
    broker_id BIGINT NOT NULL,
    request_id VARCHAR(96) NOT NULL,
    request_hash BINARY(32) NOT NULL,
    reason VARCHAR(600) NOT NULL,
    cancelled_ms BIGINT NOT NULL,
    UNIQUE KEY uk_appointment_cancel_request (actor_user_id,request_id),
    UNIQUE KEY uk_appointment_cancel_target (source_type,appointment_id),
    CONSTRAINT fk_appointment_cancel_listing FOREIGN KEY (listing_id) REFERENCES listing_info(id)
);

-- 预约原行保留；自动处分单列，不复用手工取消的操作者或请求键。
CREATE TABLE IF NOT EXISTS listing_signing_appointment_cancellation (
    source_type VARCHAR(16) NOT NULL,
    appointment_id CHAR(36) NOT NULL,
    listing_id BIGINT NOT NULL,
    approval_id CHAR(36) NOT NULL,
    appointment_actor_user_id BIGINT NOT NULL,
    broker_id BIGINT NOT NULL,
    planned_ms BIGINT NOT NULL,
    cancelled_ms BIGINT NOT NULL,
    cutoff_ms BIGINT NOT NULL,
    notice_status VARCHAR(16) NOT NULL,
    PRIMARY KEY (source_type,appointment_id),
    KEY idx_lsac_approval (approval_id,listing_id,source_type),
    KEY idx_lsac_notice (notice_status,cancelled_ms,appointment_actor_user_id),
    CONSTRAINT fk_lsac_listing FOREIGN KEY (listing_id) REFERENCES listing_info(id),
    CONSTRAINT fk_lsac_approval FOREIGN KEY (approval_id) REFERENCES listing_signing_approval(approval_id),
    CONSTRAINT ck_lsac_time CHECK (source_type IN ('FORMAL','TEMPORARY') AND cancelled_ms>0
        AND cutoff_ms>cancelled_ms AND planned_ms>=cutoff_ms),
    CONSTRAINT ck_lsac_notice CHECK (notice_status IN ('PENDING','DELIVERED'))
);
