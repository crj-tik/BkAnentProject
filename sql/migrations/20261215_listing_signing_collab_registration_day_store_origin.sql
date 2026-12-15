-- 双经纪正式登记的卖方提交动作留痕，不能用来给买方代确认或确定经营业绩。
CREATE TABLE IF NOT EXISTS listing_signing_collab_registration_day_store_origin (
    signing_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    draft_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    hold_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    collaboration_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    collaboration_version BIGINT NOT NULL,
    listing_id BIGINT NOT NULL,
    listing_version BIGINT NOT NULL,
    invitation_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    declaration_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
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
    CONSTRAINT fk_collab_register_day_reg FOREIGN KEY (signing_id) REFERENCES listing_signing_registration(signing_id),
    CONSTRAINT fk_collab_register_day_draft FOREIGN KEY (draft_id) REFERENCES listing_signing_draft(draft_id),
    CONSTRAINT fk_collab_register_day_invite FOREIGN KEY (collaboration_id) REFERENCES listing_signing_collaboration_registration(collaboration_id),
    CONSTRAINT chk_collab_register_day_origin CHECK (collaboration_version>0 AND listing_id>0 AND listing_version>=0 AND company_id>0
        AND actor_user_id>0 AND broker_id>0 AND attributed_membership_id>0 AND attributed_store_org_id>0
        AND attributed_store_business_id>0 AND attributed_mapping_version>0 AND current_membership_id>0
        AND current_store_org_id>0 AND current_store_business_id>0 AND current_mapping_version>0 AND verified_at_epoch>0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
