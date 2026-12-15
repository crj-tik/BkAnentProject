-- 仅冻结新发生的经纪业务编号变更，不从当前号推断旧期限，不授业务办理权限。
CREATE TABLE IF NOT EXISTS auth_broker_identity_history (
    event_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    subject_user_id BIGINT NOT NULL,
    subject_company_id BIGINT NULL,
    operator_user_id BIGINT NOT NULL,
    operator_revision BIGINT NOT NULL,
    action_code VARCHAR(12) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    broker_before BIGINT NULL,
    broker_after BIGINT NULL,
    revision_before BIGINT NOT NULL,
    revision_after BIGINT NOT NULL,
    effective_at DATETIME(6) NOT NULL,
    PRIMARY KEY (event_id),
    UNIQUE KEY uk_auth_broker_history_subject_revision (subject_user_id, revision_after),
    CONSTRAINT chk_auth_broker_history_versions CHECK (subject_user_id>0 AND operator_user_id>0 AND operator_revision>0
        AND revision_before>0 AND revision_after=revision_before+1 AND (subject_company_id IS NULL OR subject_company_id>0)),
    CONSTRAINT chk_auth_broker_history_actions CHECK (
        (action_code='ASSIGN' AND broker_before IS NULL AND broker_after IS NOT NULL AND broker_after>0)
        OR (action_code='REPLACE' AND broker_before IS NOT NULL AND broker_after IS NOT NULL
            AND broker_before>0 AND broker_after>0 AND broker_before<>broker_after)
        OR (action_code='REVOKE' AND broker_before IS NOT NULL AND broker_before>0 AND broker_after IS NULL))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
