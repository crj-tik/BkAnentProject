-- 只保存新完成事件的实际生成结果；旧事实不迁移、不推算。
CREATE TABLE IF NOT EXISTS listing_commission_generation (
    completion_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    signing_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL UNIQUE,
    listing_id BIGINT NOT NULL,
    outcome VARCHAR(24) NOT NULL,
    generated_ms BIGINT NOT NULL,
    CONSTRAINT ck_commission_generation CHECK (outcome IN ('GENERATED','SOURCE_UNKNOWN')),
    CONSTRAINT fk_commission_generation_completion FOREIGN KEY (completion_id) REFERENCES listing_transfer_completion(completion_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS listing_commission_side (
    commission_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    completion_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    signing_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    listing_id BIGINT NOT NULL,
    fee_side VARCHAR(8) NOT NULL,
    company_id BIGINT NOT NULL,
    actor_user_id BIGINT NOT NULL,
    broker_id BIGINT NOT NULL,
    store_org_id BIGINT NOT NULL,
    store_business_id BIGINT NOT NULL,
    terms_version BIGINT NOT NULL,
    facts_revision BIGINT NOT NULL,
    policy_id VARCHAR(96) NOT NULL,
    policy_version BIGINT NOT NULL,
    rate_bps INT NOT NULL,
    base_amount_yuan DECIMAL(20,2) NOT NULL,
    amount_yuan DECIMAL(20,2) NOT NULL,
    terms_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    data_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    completed_ms BIGINT NOT NULL,
    performance_month CHAR(7) NOT NULL,
    generated_ms BIGINT NOT NULL,
    version_no BIGINT NOT NULL,
    status VARCHAR(40) NOT NULL,
    CONSTRAINT uq_commission_completion_side UNIQUE(completion_id,fee_side),
    CONSTRAINT uq_commission_signing_side UNIQUE(signing_id,fee_side),
    CONSTRAINT ck_commission_side CHECK (fee_side IN ('BUYER','SELLER') AND version_no>=1
        AND rate_bps BETWEEN 0 AND 10000 AND base_amount_yuan>0 AND amount_yuan>=0
        AND status IN ('PENDING_BROKER_CONFIRMATION','PENDING_ISSUE_REVIEW','CONFIRMED')),
    CONSTRAINT fk_commission_side_generation FOREIGN KEY (completion_id) REFERENCES listing_commission_generation(completion_id),
    INDEX idx_commission_original_scope_month(company_id,actor_user_id,broker_id,performance_month,completed_ms)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 针对每次精确版本的不可变动作，无金额、费率或业绩月份入参。
CREATE TABLE IF NOT EXISTS listing_commission_action (
    decision_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    commission_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    actor_user_id BIGINT NOT NULL,
    company_id BIGINT NOT NULL,
    request_id VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    request_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    kind VARCHAR(40) NOT NULL,
    reviewed_version BIGINT NOT NULL,
    resulting_version BIGINT NOT NULL,
    data_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    resulting_status VARCHAR(40) NOT NULL,
    reason VARCHAR(4000) NULL,
    decided_ms BIGINT NOT NULL,
    CONSTRAINT uq_commission_action_request UNIQUE(actor_user_id,request_id),
    CONSTRAINT uq_commission_action_version UNIQUE(commission_id,resulting_version),
    CONSTRAINT ck_commission_action CHECK (reviewed_version>=1 AND resulting_version=reviewed_version+1
      AND kind IN ('COMMISSION_CONFIRMED','COMMISSION_ISSUE_RECORDED','COMMISSION_ISSUE_REVIEWED')),
    CONSTRAINT fk_commission_action_side FOREIGN KEY(commission_id) REFERENCES listing_commission_side(commission_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
