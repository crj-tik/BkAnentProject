-- 两侧确认独立冻结，以候选快照为界，不更新签约登记或主位。
CREATE TABLE IF NOT EXISTS listing_signing_collaboration_correction_confirm (
    proposal_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    side VARCHAR(8) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    actor_user_id BIGINT NOT NULL,
    request_id VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    snapshot_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    profile_id BIGINT NOT NULL,
    attestation_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    identity_revision BIGINT NOT NULL,
    confirmed_ms BIGINT NOT NULL,
    PRIMARY KEY (proposal_id,side),
    UNIQUE KEY uk_sign_collab_corr_confirm_req (actor_user_id,request_id),
    CONSTRAINT fk_sign_collab_corr_confirm_proposal FOREIGN KEY (proposal_id) REFERENCES listing_signing_collaboration_correction(proposal_id),
    CONSTRAINT ck_sign_collab_corr_confirm_side CHECK (side IN ('BUYER','SELLER') AND identity_revision >= 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
