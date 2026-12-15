-- 归档同一次明确退回补正的原作用，不回填旧材料或主动补件。
CREATE TABLE IF NOT EXISTS listing_transfer_correction_day_store_origin (
    submission_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    listing_id BIGINT NOT NULL,
    signing_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    approval_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    hold_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    signing_revision BIGINT NOT NULL,
    evidence_revision BIGINT NOT NULL,
    material_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    return_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    returned_submission_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    returned_evidence_revision BIGINT NOT NULL,
    returned_material_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    business_date DATE NOT NULL,
    company_id BIGINT NOT NULL,
    actor_user_id BIGINT NOT NULL,
    broker_id BIGINT NOT NULL,
    attributed_membership_id BIGINT NOT NULL,
    attributed_store_org_id BIGINT NOT NULL,
    attributed_store_business_id BIGINT NOT NULL,
    attributed_mapping_version BIGINT NOT NULL,
    current_membership_id BIGINT NOT NULL,
    current_store_org_id BIGINT NOT NULL,
    current_store_business_id BIGINT NOT NULL,
    current_mapping_version BIGINT NOT NULL,
    command_id VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    operation_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    ingress_body_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    receipt_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    verified_at_epoch BIGINT NOT NULL,
    CONSTRAINT fk_listing_transfer_correction_day_new FOREIGN KEY (submission_id) REFERENCES listing_transfer_submission(submission_id),
    CONSTRAINT fk_listing_transfer_correction_day_prior FOREIGN KEY (returned_submission_id) REFERENCES listing_transfer_submission(submission_id),
    CONSTRAINT fk_listing_transfer_correction_day_return FOREIGN KEY (return_id) REFERENCES listing_transfer_return(return_id),
    CONSTRAINT chk_listing_transfer_correction_day_origin CHECK (listing_id>0 AND signing_revision>0 AND returned_evidence_revision>0 AND evidence_revision>1
        AND evidence_revision-1=returned_evidence_revision AND submission_id<>returned_submission_id AND company_id>0
        AND actor_user_id>0 AND broker_id>0 AND attributed_membership_id>0 AND attributed_store_org_id>0
        AND attributed_store_business_id>0 AND attributed_mapping_version>0 AND current_membership_id>0
        AND current_store_org_id>0 AND current_store_business_id>0 AND current_mapping_version>0 AND verified_at_epoch>0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
