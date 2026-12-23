-- 原合同主位继续要求真实 signing_id，本表只承载未正式签约的队列及递补持位。
CREATE TABLE IF NOT EXISTS listing_signing_waitlist_cycle (
    listing_id BIGINT NOT NULL,
    sale_review_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    next_sequence BIGINT NOT NULL DEFAULT 1,
    opened_ms BIGINT NOT NULL,
    completion_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
    PRIMARY KEY (listing_id,sale_review_id),
    UNIQUE KEY uq_waitlist_sealed_completion(completion_id),
    CONSTRAINT fk_waitlist_cycle_listing FOREIGN KEY (listing_id) REFERENCES listing_info(id),
    CHECK (next_sequence>0 AND opened_ms>0)
) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS listing_signing_waitlist_entry (
    waitlist_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    listing_id BIGINT NOT NULL,
    sale_review_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    queue_sequence BIGINT NOT NULL,
    company_id BIGINT NOT NULL,
    original_store BIGINT NOT NULL,
    listing_version BIGINT NOT NULL,
    buyer_profile BIGINT NOT NULL,
    seller_profile BIGINT NOT NULL,
    buyer_attestation CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    buyer_identity_version BIGINT NOT NULL,
    seller_attestation CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    seller_identity_version BIGINT NOT NULL,
    original_actor BIGINT NOT NULL,
    original_broker BIGINT NOT NULL,
    seller_actor BIGINT NOT NULL,
    seller_broker BIGINT NOT NULL,
    intake_origin CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    intake_mode VARCHAR(10) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    intake_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    enqueued_ms BIGINT NOT NULL,
    stage VARCHAR(18) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    version_no BIGINT NOT NULL,
    promotion_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
    promotion_trigger_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
    promoted_ms BIGINT NULL,
    expires_ms BIGINT NULL,
    confirmed_ms BIGINT NULL,
    confirmed_by BIGINT NULL,
    signing_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
    waiting_buyer BIGINT GENERATED ALWAYS AS (CASE WHEN stage IN ('WAITING','RESERVED','CONFIRMED') THEN buyer_profile END) STORED,
    held_listing BIGINT GENERATED ALWAYS AS (CASE WHEN stage IN ('RESERVED','CONFIRMED') THEN listing_id END) STORED,
    PRIMARY KEY (waitlist_id),
    UNIQUE KEY uq_waitlist_buyer_open (listing_id,sale_review_id,waiting_buyer),
    UNIQUE KEY uq_waitlist_position (listing_id,sale_review_id,queue_sequence),
    UNIQUE KEY uq_waitlist_listing_promotion (held_listing),
    UNIQUE KEY uq_waitlist_promotion_id(promotion_id),
    UNIQUE KEY uq_waitlist_real_signing (signing_id),
    KEY ix_waitlist_listing_stage (listing_id,sale_review_id,stage,queue_sequence),
    KEY ix_waitlist_expiry (stage,expires_ms,waitlist_id),
    KEY ix_waitlist_original_actor (original_actor,company_id,original_store,stage),
    CONSTRAINT fk_waitlist_entry_cycle FOREIGN KEY (listing_id,sale_review_id)
        REFERENCES listing_signing_waitlist_cycle(listing_id,sale_review_id),
    CONSTRAINT fk_waitlist_entry_contract FOREIGN KEY (signing_id) REFERENCES listing_signing_registration(signing_id),
    CHECK (stage IN ('WAITING','RESERVED','CONFIRMED','REGISTERED','LEFT','EXPIRED','INELIGIBLE','SEALED')),
    CHECK (intake_mode IN ('SINGLE','DUAL') AND company_id>0 AND original_store>0 AND queue_sequence>0
        AND buyer_profile>0 AND seller_profile>0 AND buyer_profile<>seller_profile AND original_actor>0 AND original_broker>0
        AND seller_actor>0 AND seller_broker>0 AND enqueued_ms>0 AND version_no>0 AND listing_version>=0
        AND buyer_identity_version>=0 AND seller_identity_version>=0),
    CHECK ((promotion_id IS NULL AND promotion_trigger_id IS NULL AND promoted_ms IS NULL AND expires_ms IS NULL)
        OR (promotion_id IS NOT NULL AND promotion_trigger_id IS NOT NULL AND promoted_ms IS NOT NULL AND expires_ms=promoted_ms+259200000)),
    CHECK ((confirmed_ms IS NULL AND confirmed_by IS NULL) OR (confirmed_ms IS NOT NULL AND confirmed_by>0
        AND promoted_ms IS NOT NULL AND confirmed_ms>=promoted_ms AND confirmed_ms<expires_ms)),
    CHECK ((stage='REGISTERED' AND signing_id IS NOT NULL AND confirmed_ms IS NOT NULL)
        OR (stage<>'REGISTERED' AND signing_id IS NULL)),
    CHECK (stage NOT IN ('RESERVED','CONFIRMED','EXPIRED') OR promotion_id IS NOT NULL),
    CHECK (stage<>'CONFIRMED' OR confirmed_ms IS NOT NULL)
) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS listing_signing_waitlist_action (
    listing_id BIGINT NOT NULL, actor_id BIGINT NOT NULL,
    request_id VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    action_kind VARCHAR(12) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    action_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    waitlist_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
    action_status VARCHAR(18) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    entry_version BIGINT NULL, position_no INT NULL, queue_full BOOLEAN NOT NULL,
    deadline_ms BIGINT NULL, completed_ms BIGINT NOT NULL,
    PRIMARY KEY(actor_id,request_id),
    CONSTRAINT fk_waitlist_action_entry FOREIGN KEY(waitlist_id) REFERENCES listing_signing_waitlist_entry(waitlist_id),
    CHECK(action_kind IN ('ENQUEUE','WITHDRAW','CONFIRM') AND completed_ms>0 AND actor_id>0)
) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS listing_signing_waitlist_notice (
    notice_key VARCHAR(100) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    waitlist_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    listing_id BIGINT NOT NULL,
    event_type VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    recipient_id BIGINT NOT NULL,
    event_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    event_ms BIGINT NOT NULL,
    notice_receipt BIGINT NULL,
    PRIMARY KEY (notice_key),
    UNIQUE KEY uq_waitlist_notice_event (event_type,waitlist_id,event_id),
    KEY ix_waitlist_notice_pending (notice_receipt,event_ms,notice_key),
    CONSTRAINT fk_waitlist_notice_entry FOREIGN KEY(waitlist_id) REFERENCES listing_signing_waitlist_entry(waitlist_id),
    CHECK(event_type IN ('PROMOTED','COMPLETED') AND recipient_id>0 AND event_ms>0)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS listing_hr_waitlist_handler (
    waitlist_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    listing_id BIGINT NOT NULL,
    case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    version_no BIGINT NOT NULL,
    target_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    previous_actor BIGINT NOT NULL,
    previous_broker BIGINT NOT NULL,
    next_actor BIGINT NOT NULL,
    next_broker BIGINT NOT NULL,
    original_store BIGINT NOT NULL,
    predecessor CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    source_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    prepared_id CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    effect_id CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    PRIMARY KEY(waitlist_id,case_ref,version_no),
    UNIQUE KEY uq_waitlist_hr_prepare(prepared_id),
    UNIQUE KEY uq_waitlist_hr_effect(effect_id),
    KEY ix_waitlist_hr_current (next_actor,waitlist_id),
    CONSTRAINT fk_waitlist_hr_entry FOREIGN KEY(waitlist_id) REFERENCES listing_signing_waitlist_entry(waitlist_id),
    CHECK (version_no>0 AND original_store>0 AND previous_actor>0 AND previous_broker>0 AND next_actor>0 AND next_broker>0
         AND previous_actor<>next_actor)
) ENGINE=InnoDB;
