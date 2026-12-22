-- 首版仅记录真实内部部门办理：不读取外部账号，不补写历史，没有默认授权或 DML。
CREATE TABLE IF NOT EXISTS marketing_hr_internal_case_mq_consent (
    packet_id VARCHAR(40) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
    draft_id CHAR(40) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    draft_revision BIGINT NOT NULL,
    confirmation_id VARCHAR(40) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    frozen_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    preview_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    company_id BIGINT NOT NULL,
    author_user_id BIGINT NOT NULL,
    original_store_id BIGINT NOT NULL,
    original_broker_id BIGINT NOT NULL,
    department_id BIGINT NOT NULL,
    operator_user_id BIGINT NOT NULL,
    auth_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    CONSTRAINT uk_hr_internal_case_mq_confirmation UNIQUE (confirmation_id),
    CONSTRAINT uk_hr_internal_case_mq_consent_draft UNIQUE (draft_id,draft_revision),
    CONSTRAINT ck_hr_internal_case_mq_consent CHECK(draft_revision>0 AND company_id>0 AND author_user_id>0 AND original_store_id>0
        AND original_broker_id>0 AND department_id>0 AND operator_user_id>0 AND operator_user_id<>author_user_id)
) ENGINE=InnoDB DEFAULT CHARACTER SET ascii COLLATE ascii_bin;

CREATE TABLE IF NOT EXISTS marketing_hr_internal_case_mq_right (
    right_id CHAR(36) NOT NULL PRIMARY KEY,
    packet_id VARCHAR(40) NOT NULL,
    part VARCHAR(6) NOT NULL,
    part_hash CHAR(64) NOT NULL,
    reviewer_id BIGINT NOT NULL,
    evidence_ref VARCHAR(128) NOT NULL,
    expires_epoch BIGINT NOT NULL,
    revoked_by BIGINT NULL,
    revoked_epoch BIGINT NULL,
    CONSTRAINT fk_hr_internal_case_mq_right_consent FOREIGN KEY(packet_id) REFERENCES marketing_hr_internal_case_mq_consent(packet_id),
    CONSTRAINT ck_hr_internal_case_mq_right CHECK(part IN ('BODY','IMAGE') AND reviewer_id>0 AND expires_epoch>0
        AND ((revoked_by IS NULL AND revoked_epoch IS NULL) OR (revoked_by>0 AND revoked_epoch>0)))
) ENGINE=InnoDB DEFAULT CHARACTER SET ascii COLLATE ascii_bin;

CREATE TABLE IF NOT EXISTS marketing_hr_internal_case_mq_approval (
    decision_id CHAR(36) NOT NULL PRIMARY KEY,
    packet_id VARCHAR(40) NOT NULL,
    reviewer_id BIGINT NOT NULL,
    body_right_id CHAR(36) NOT NULL,
    image_right_id CHAR(36) NOT NULL,
    target_digest CHAR(64) NOT NULL,
    auth_hash CHAR(64) NOT NULL,
    CONSTRAINT uk_hr_internal_case_mq_approval_packet UNIQUE(packet_id),
    CONSTRAINT fk_hr_internal_case_mq_approval_consent FOREIGN KEY(packet_id) REFERENCES marketing_hr_internal_case_mq_consent(packet_id),
    CONSTRAINT fk_hr_internal_case_mq_approval_body FOREIGN KEY(body_right_id) REFERENCES marketing_hr_internal_case_mq_right(right_id),
    CONSTRAINT fk_hr_internal_case_mq_approval_image FOREIGN KEY(image_right_id) REFERENCES marketing_hr_internal_case_mq_right(right_id),
    CONSTRAINT ck_hr_internal_case_mq_approval CHECK(reviewer_id>0 AND body_right_id<>image_right_id)
) ENGINE=InnoDB DEFAULT CHARACTER SET ascii COLLATE ascii_bin;

CREATE TABLE IF NOT EXISTS marketing_hr_internal_case_mq_attempt (
    attempt_id CHAR(36) NOT NULL PRIMARY KEY,
    receipt_id CHAR(36) NOT NULL,
    decision_id CHAR(36) NOT NULL,
    facts_hash CHAR(64) NOT NULL,
    original_deadline_epoch BIGINT NOT NULL,
    queue_auth_hash CHAR(64) NOT NULL,
    CONSTRAINT uk_hr_internal_case_mq_attempt_decision UNIQUE(decision_id),
    CONSTRAINT uk_hr_internal_case_mq_attempt_receipt UNIQUE(receipt_id),
    CONSTRAINT fk_hr_internal_case_mq_attempt_approval FOREIGN KEY(decision_id) REFERENCES marketing_hr_internal_case_mq_approval(decision_id),
    CONSTRAINT fk_hr_internal_case_mq_native_attempt FOREIGN KEY(attempt_id) REFERENCES marketing_publication_delivery_attempt(attempt_id),
    CONSTRAINT ck_hr_internal_case_mq_attempt CHECK(original_deadline_epoch>0)
) ENGINE=InnoDB DEFAULT CHARACTER SET ascii COLLATE ascii_bin;
