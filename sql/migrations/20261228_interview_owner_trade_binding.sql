-- 正式卖方原成交资格不可变；不写入身份证、联系方式、材料正文或原件。
CREATE TABLE IF NOT EXISTS interview_owner_trade_binding (
    session_id BIGINT NOT NULL PRIMARY KEY,
    case_id BIGINT NOT NULL,
    creator_user_id BIGINT NOT NULL,
    company_id BIGINT NOT NULL,
    broker_id BIGINT NOT NULL,
    request_id VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    request_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    listing_id BIGINT NOT NULL,
    signing_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    completion_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    seller_profile_id BIGINT NOT NULL,
    formal_attestation_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    identity_revision BIGINT NOT NULL,
    original_source_ref VARCHAR(76) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    original_outcome VARCHAR(10) NOT NULL,
    completed_ms BIGINT NOT NULL,
    void_confirmation_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
    voided_ms BIGINT NULL,
    verified_ms BIGINT NOT NULL,
    permission_revision BIGINT NOT NULL,
    credential_epoch BIGINT NOT NULL,
    CONSTRAINT uq_owner_trade_interview_case UNIQUE (case_id),
    CONSTRAINT uq_owner_trade_interview_request UNIQUE (creator_user_id,request_id),
    CONSTRAINT fk_owner_trade_interview_session FOREIGN KEY (session_id) REFERENCES interview_session(id),
    CONSTRAINT fk_owner_trade_interview_case FOREIGN KEY (case_id) REFERENCES interview_case(id),
    CONSTRAINT chk_owner_trade_interview_outcome CHECK (
      (original_outcome='SUCCESS' AND void_confirmation_id IS NULL AND voided_ms IS NULL)
      OR (original_outcome='FAILURE' AND void_confirmation_id IS NOT NULL AND voided_ms IS NOT NULL AND voided_ms>=completed_ms))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
