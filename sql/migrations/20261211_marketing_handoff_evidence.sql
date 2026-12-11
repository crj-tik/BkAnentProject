-- 两类站内证据各自升版；仅保存引用，不写人员权限、业务移交或客户资料。
CREATE TABLE IF NOT EXISTS marketing_handoff_evidence (
    evidence_kind VARCHAR(16) NOT NULL,
    evidence_ref CHAR(36) NOT NULL,
    evidence_version BIGINT NOT NULL,
    company_id BIGINT NOT NULL,
    outgoing_user_id BIGINT NOT NULL,
    receiver_user_id BIGINT NOT NULL,
    receiver_broker_id BIGINT NOT NULL,
    administrator_id BIGINT NOT NULL,
    evidence_code VARCHAR(96) NOT NULL,
    valid_from TIMESTAMP(6) NOT NULL,
    expires_at TIMESTAMP(6) NOT NULL,
    recorded_at TIMESTAMP(6) NOT NULL,
    revoked BOOLEAN NOT NULL,
    PRIMARY KEY (evidence_kind, evidence_ref, evidence_version),
    CONSTRAINT ck_mhe_subject CHECK (
        ((evidence_kind='ASSIGNMENT' AND outgoing_user_id>0 AND outgoing_user_id<>receiver_user_id)
        OR (evidence_kind='DUTY' AND outgoing_user_id=0))
        AND company_id>0 AND receiver_user_id>0 AND receiver_broker_id>0
        AND administrator_id>0 AND administrator_id<>receiver_user_id
    ),
    CONSTRAINT ck_mhe_window CHECK (evidence_version>0 AND expires_at>valid_from)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
