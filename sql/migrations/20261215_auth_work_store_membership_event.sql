-- 台账仅记录新目录动作，无数据回填；原冻结映射和授权事件不得重写。
CREATE TABLE IF NOT EXISTS auth_work_store_membership_event (
    membership_id BIGINT NOT NULL,
    event_slot VARCHAR(8) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    action_code VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    user_id BIGINT NOT NULL,
    company_id BIGINT NOT NULL,
    store_org_id BIGINT NOT NULL,
    store_business_id BIGINT NOT NULL,
    store_org_revision BIGINT NOT NULL,
    valid_from DATETIME(6) NOT NULL,
    planned_until DATETIME(6) NULL,
    event_at DATETIME(6) NOT NULL,
    operator_user_id BIGINT NOT NULL,
    auth_event_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    PRIMARY KEY (membership_id,event_slot),
    KEY idx_auth_work_store_day (user_id,valid_from,membership_id),
    KEY idx_auth_work_store_event (auth_event_id),
    CONSTRAINT fk_auth_work_store_membership FOREIGN KEY (membership_id) REFERENCES auth_org_membership(id),
    CONSTRAINT chk_auth_work_store_identity CHECK (user_id>0 AND company_id>0 AND store_org_id>0
        AND store_business_id>0 AND store_org_revision>0 AND operator_user_id>0),
    CONSTRAINT chk_auth_work_store_times CHECK (planned_until IS NULL OR planned_until>valid_from),
    CONSTRAINT chk_auth_work_store_actions CHECK (
        (event_slot='OPEN' AND (
                (action_code IN ('ADD_EFFECTIVE','MOVE_IN') AND event_at=valid_from)
                OR (action_code='ADD_SCHEDULED' AND event_at<valid_from)))
        OR (event_slot='CLOSE' AND (
                (action_code IN ('END','MOVE_OUT') AND event_at>=valid_from)
                OR (action_code='CANCEL' AND event_at<valid_from)))
    )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
