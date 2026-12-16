-- 原过户办结凭证不做修改；发起和独立确认分别只追加。
CREATE TABLE IF NOT EXISTS listing_transfer_void_request (
    proposal_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    completion_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    company_id BIGINT NOT NULL,
    proposer_user_id BIGINT NOT NULL,
    proposer_key VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    completion_digest BINARY(32) NOT NULL,
    proposal_digest BINARY(32) NOT NULL,
    proposed_ms BIGINT NOT NULL,
    CONSTRAINT uq_void_request_completion UNIQUE (completion_id),
    CONSTRAINT uq_void_initiator_key UNIQUE (proposer_user_id, proposer_key),
    CONSTRAINT uq_void_proposal_binding UNIQUE (proposal_id, completion_id, proposer_user_id),
    CONSTRAINT fk_void_request_completion FOREIGN KEY (completion_id) REFERENCES listing_transfer_completion(completion_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS listing_transfer_void_confirmation (
    confirmation_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    proposal_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    completion_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    proposer_user_id BIGINT NOT NULL,
    reviewer_user_id BIGINT NOT NULL,
    reviewer_key VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    decision_digest BINARY(32) NOT NULL,
    confirmed_ms BIGINT NOT NULL,
    authority_version BIGINT NOT NULL,
    permission_revision BIGINT NOT NULL,
    credential_epoch BIGINT NOT NULL,
    CONSTRAINT uq_void_confirm_proposal UNIQUE (proposal_id),
    CONSTRAINT uq_void_confirm_completion UNIQUE (completion_id),
    CONSTRAINT uq_void_reviewer_key UNIQUE (reviewer_user_id, reviewer_key),
    CONSTRAINT fk_void_exact_proposal FOREIGN KEY (proposal_id, completion_id, proposer_user_id)
        REFERENCES listing_transfer_void_request(proposal_id, completion_id, proposer_user_id),
    CONSTRAINT chk_void_distinct_actors CHECK (reviewer_user_id <> proposer_user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
