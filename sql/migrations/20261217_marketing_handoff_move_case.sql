-- 已核验调店事件与同案专项指派/在岗证的不可变关系；不回填、不签收、不办结。
CREATE TABLE IF NOT EXISTS marketing_handoff_move_case (
    auth_event_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    company_id BIGINT NOT NULL,
    outgoing_user_id BIGINT NOT NULL,
    original_store_id BIGINT NOT NULL,
    original_membership_id BIGINT NOT NULL,
    receiver_user_id BIGINT NOT NULL,
    assignment_kind VARCHAR(16) NOT NULL,
    assignment_ref CHAR(36) NOT NULL,
    assignment_version BIGINT NOT NULL,
    duty_kind VARCHAR(16) NOT NULL,
    duty_ref CHAR(36) NOT NULL,
    duty_version BIGINT NOT NULL,
    assigner_user_id BIGINT NOT NULL,
    duty_verifier_user_id BIGINT NOT NULL,
    scope_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    created_at TIMESTAMP(6) NOT NULL,
    PRIMARY KEY (auth_event_id),
    CONSTRAINT uk_mhmc_case UNIQUE (case_ref),
    CONSTRAINT uk_mhmc_assignment UNIQUE (assignment_ref,assignment_version),
    CONSTRAINT fk_mhmc_assignment FOREIGN KEY (assignment_kind,assignment_ref,assignment_version)
        REFERENCES marketing_handoff_evidence(evidence_kind,evidence_ref,evidence_version),
    CONSTRAINT fk_mhmc_duty FOREIGN KEY (duty_kind,duty_ref,duty_version)
        REFERENCES marketing_handoff_evidence(evidence_kind,evidence_ref,evidence_version),
    CONSTRAINT ck_mhmc_scope CHECK (assignment_kind='ASSIGNMENT' AND duty_kind='DUTY' AND company_id>0
        AND outgoing_user_id>0 AND receiver_user_id>0 AND outgoing_user_id<>receiver_user_id
        AND original_store_id>0 AND original_membership_id>0 AND assignment_version>0 AND duty_version>0
        AND assigner_user_id>0 AND assigner_user_id<>receiver_user_id
        AND duty_verifier_user_id>0 AND duty_verifier_user_id<>receiver_user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
