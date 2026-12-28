-- 过户原件仅存 Listing 私有业务账，不产生媒体或公开链接；原材料账字段不变。
CREATE TABLE IF NOT EXISTS listing_transfer_attachment (
    attachment_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    listing_id BIGINT NOT NULL,
    signing_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    actor_user_id BIGINT NOT NULL,
    broker_id BIGINT NOT NULL,
    file_name VARCHAR(180) NOT NULL,
    content_type VARCHAR(80) NOT NULL,
    total_bytes INT NOT NULL,
    sha256 BINARY(32) NOT NULL,
    chunk_count INT NOT NULL,
    created_ms BIGINT NOT NULL,
    is_complete BOOLEAN NOT NULL DEFAULT FALSE,
    CONSTRAINT chk_transfer_attachment_size CHECK (total_bytes BETWEEN 1 AND 5242880 AND chunk_count BETWEEN 1 AND 10),
    INDEX idx_transfer_attachment_staging (listing_id,signing_id,actor_user_id,created_ms),
    CONSTRAINT fk_transfer_attachment_signing FOREIGN KEY (signing_id) REFERENCES listing_signing_registration(signing_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS listing_transfer_attachment_chunk (
    attachment_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    chunk_index INT NOT NULL,
    content MEDIUMBLOB NOT NULL,
    PRIMARY KEY (attachment_id,chunk_index),
    CONSTRAINT chk_transfer_chunk_index CHECK (chunk_index BETWEEN 0 AND 9),
    CONSTRAINT fk_transfer_chunk_attachment FOREIGN KEY (attachment_id) REFERENCES listing_transfer_attachment(attachment_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS listing_transfer_submission_attachment (
    submission_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    attachment_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    PRIMARY KEY (submission_id,attachment_id),
    CONSTRAINT fk_transfer_manifest_submission FOREIGN KEY (submission_id) REFERENCES listing_transfer_submission(submission_id),
    CONSTRAINT fk_transfer_manifest_attachment FOREIGN KEY (attachment_id) REFERENCES listing_transfer_attachment(attachment_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 旧作废提案没有理由或状态效果证据，保持原摘要和历史，不推测补写。
CREATE TABLE IF NOT EXISTS listing_transfer_void_reason (
    proposal_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    reason VARCHAR(600) NOT NULL,
    authority_version BIGINT NOT NULL,
    permission_revision BIGINT NOT NULL,
    credential_epoch BIGINT NOT NULL,
    CONSTRAINT fk_transfer_void_reason_proposal FOREIGN KEY (proposal_id) REFERENCES listing_transfer_void_request(proposal_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS listing_transfer_void_effect (
    confirmation_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    completion_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL UNIQUE,
    listing_id BIGINT NOT NULL,
    signing_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    approval_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    released_hold_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    revision_before BIGINT NOT NULL,
    revision_after BIGINT NOT NULL,
    listing_version_before BIGINT NOT NULL,
    listing_version_after BIGINT NOT NULL,
    status_record_id BIGINT NOT NULL,
    index_event_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    effected_ms BIGINT NOT NULL,
    CONSTRAINT fk_transfer_void_effect_confirmation FOREIGN KEY (confirmation_id) REFERENCES listing_transfer_void_confirmation(confirmation_id),
    CONSTRAINT fk_transfer_void_effect_completion FOREIGN KEY (completion_id) REFERENCES listing_transfer_completion(completion_id),
    CONSTRAINT chk_transfer_void_effect_revision CHECK (revision_after=revision_before+1 AND listing_version_after=listing_version_before+1)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 原动作及签入时可核授权版本快照；老历史缺证不补，不存凭证原文。
CREATE TABLE IF NOT EXISTS listing_transfer_action_authority (
    action_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    action_kind VARCHAR(16) NOT NULL,
    listing_id BIGINT NOT NULL,
    signing_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    actor_user_id BIGINT NOT NULL,
    company_id BIGINT NULL,
    broker_id BIGINT NULL,
    permission_revision BIGINT NOT NULL,
    credential_epoch BIGINT NOT NULL,
    permission_hash BINARY(32) NOT NULL,
    signed_operation VARCHAR(96) NOT NULL,
    recorded_ms BIGINT NOT NULL,
    CONSTRAINT chk_transfer_authority_action CHECK (action_kind IN ('SUBMIT','RETURN','COMPLETE','TERMINATE')),
    INDEX idx_transfer_authority_history (listing_id,signing_id,recorded_ms,action_id),
    CONSTRAINT fk_transfer_action_signing FOREIGN KEY (signing_id) REFERENCES listing_signing_registration(signing_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
