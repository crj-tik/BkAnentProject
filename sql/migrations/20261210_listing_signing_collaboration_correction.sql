-- 只追加退回后拟补正快照，同一签约仍使用原主位和原历史流水。
CREATE TABLE IF NOT EXISTS listing_signing_collaboration_correction (
    proposal_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    signing_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    base_registration_revision BIGINT NOT NULL,
    proposal_version BIGINT NOT NULL,
    hold_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    return_event_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    actor_user_id BIGINT NOT NULL,
    request_id VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    request_hash BINARY(32) NOT NULL,
    signed_at_ms BIGINT NOT NULL,
    declared_price_yuan DECIMAL(16,2) NOT NULL,
    declared_evidence VARCHAR(600) NOT NULL,
    reason VARCHAR(600) NOT NULL,
    proposed_ms BIGINT NOT NULL,
    PRIMARY KEY (proposal_id),
    UNIQUE KEY uk_sign_collab_correction_version (signing_id,base_registration_revision,proposal_version),
    UNIQUE KEY uk_sign_collab_correction_request (actor_user_id,request_id),
    CONSTRAINT fk_sign_collab_correction_deal FOREIGN KEY (signing_id) REFERENCES listing_signing_collaboration_registration(signing_id),
    CONSTRAINT fk_sign_collab_correction_return FOREIGN KEY (signing_id,base_registration_revision) REFERENCES listing_signing_revision(signing_id,revision_after),
    CONSTRAINT ck_sign_collab_correction_version CHECK (base_registration_revision > 0 AND proposal_version > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
