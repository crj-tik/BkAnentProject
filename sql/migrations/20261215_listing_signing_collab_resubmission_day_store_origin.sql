-- 双经纪重提独立冻结本次日归属及原退回和原材料摘要，不回填历史。
CREATE TABLE IF NOT EXISTS listing_signing_collab_resubmission_day_store_origin (
    signing_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    revision_after BIGINT NOT NULL,
    event_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    hold_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    listing_id BIGINT NOT NULL,
    listing_version BIGINT NOT NULL,
    collaboration_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    proposal_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    proposal_version BIGINT NOT NULL,
    proposal_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    return_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    return_revision BIGINT NOT NULL,
    return_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    prior_revision BIGINT NOT NULL,
    prior_listing_version BIGINT NOT NULL,
    prior_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    revision_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    party_proof_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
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
    PRIMARY KEY(signing_id,revision_after),
    CONSTRAINT fk_collab_sign_resubmit_day_rev FOREIGN KEY (signing_id,revision_after) REFERENCES listing_signing_revision(signing_id,revision_after),
    CONSTRAINT fk_collab_sign_resubmit_day_return FOREIGN KEY (signing_id,return_revision) REFERENCES listing_signing_revision(signing_id,revision_after),
    CONSTRAINT chk_collab_sign_resubmit_day_origin CHECK (proposal_version>0 AND return_revision>1 AND revision_after>return_revision
        AND revision_after-1=return_revision AND prior_revision=return_revision-1 AND event_id<>return_id
        AND prior_listing_version>=0 AND listing_id>0 AND listing_version>=0 AND company_id>0
        AND actor_user_id>0 AND broker_id>0 AND attributed_membership_id>0 AND attributed_store_org_id>0
        AND attributed_store_business_id>0 AND attributed_mapping_version>0 AND current_membership_id>0
        AND current_store_org_id>0 AND current_store_business_id>0 AND current_mapping_version>0 AND verified_at_epoch>0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
