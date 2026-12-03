-- Target database: bk_marketing. No legacy content or campaign references are consumed here.
CREATE TABLE IF NOT EXISTS marketing_workflow_draft (
    content_id VARCHAR(40) NOT NULL,
    owner_user_id BIGINT NOT NULL,
    current_revision BIGINT NOT NULL,
    active_review_task_id VARCHAR(128) NULL,
    review_expires_at TIMESTAMP(6) NULL,
    PRIMARY KEY (content_id),
    CONSTRAINT ck_mwd_current_revision CHECK (current_revision > 0),
    CONSTRAINT ck_mwd_review_lease CHECK ((active_review_task_id IS NULL) = (review_expires_at IS NULL))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS marketing_workflow_draft_revision (
    content_id VARCHAR(40) NOT NULL,
    revision_no BIGINT NOT NULL,
    content_hash CHAR(64) NOT NULL,
    draft_json LONGTEXT NOT NULL,
    listing_snapshot_json LONGTEXT NOT NULL,
    created_at TIMESTAMP(6) NOT NULL,
    PRIMARY KEY (content_id, revision_no),
    CONSTRAINT fk_mwd_revision_draft FOREIGN KEY (content_id) REFERENCES marketing_workflow_draft(content_id),
    CONSTRAINT ck_mwd_revision_number CHECK (revision_no > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS marketing_workflow_draft_task (
    task_id VARCHAR(128) NOT NULL,
    idempotency_scope CHAR(64) NOT NULL,
    owner_user_id BIGINT NOT NULL,
    run_id VARCHAR(128) NOT NULL,
    session_id VARCHAR(128) NOT NULL,
    workflow_id VARCHAR(128) NOT NULL,
    action_name VARCHAR(64) NOT NULL,
    initial_request_json LONGTEXT NOT NULL,
    stage VARCHAR(32) NOT NULL,
    state_json LONGTEXT NULL,
    checkpoint_json LONGTEXT NULL,
    PRIMARY KEY (task_id),
    UNIQUE KEY uk_mwd_task_idempotency (idempotency_scope),
    CONSTRAINT ck_mwd_task_stage CHECK (stage IN ('INITIAL','SAVE_SOURCE','REVIEW','REVIEW_SOURCE','PRICE','PRICE_SOURCE','DONE'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS marketing_workflow_draft_receipt (
    task_id VARCHAR(128) NOT NULL,
    request_message_id VARCHAR(128) NOT NULL,
    request_hash CHAR(64) NOT NULL,
    result_json LONGTEXT NOT NULL,
    PRIMARY KEY (task_id, request_message_id),
    CONSTRAINT fk_mwd_receipt_task FOREIGN KEY (task_id) REFERENCES marketing_workflow_draft_task(task_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS marketing_workflow_draft_audit (
    task_id VARCHAR(128) NOT NULL,
    request_message_id VARCHAR(128) NOT NULL,
    event_kind VARCHAR(32) NOT NULL,
    owner_user_id BIGINT NOT NULL,
    approval_id VARCHAR(128) NULL,
    decision_id VARCHAR(128) NULL,
    dependency_result_id VARCHAR(128) NULL,
    details_json LONGTEXT NOT NULL,
    recorded_at TIMESTAMP(6) NOT NULL,
    PRIMARY KEY (task_id, request_message_id, event_kind),
    UNIQUE KEY uk_mwd_audit_approval (approval_id),
    UNIQUE KEY uk_mwd_audit_decision (decision_id),
    UNIQUE KEY uk_mwd_audit_dependency (dependency_result_id),
    CONSTRAINT fk_mwd_audit_task FOREIGN KEY (task_id) REFERENCES marketing_workflow_draft_task(task_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS marketing_workflow_draft_approval (
    approval_id VARCHAR(128) NOT NULL,
    content_id VARCHAR(40) NOT NULL,
    revision_no BIGINT NOT NULL,
    task_id VARCHAR(128) NOT NULL,
    owner_user_id BIGINT NOT NULL,
    confirmed_listing_snapshot_json LONGTEXT NOT NULL,
    approved_at TIMESTAMP(6) NOT NULL,
    PRIMARY KEY (approval_id),
    UNIQUE KEY uk_mwd_approval_revision (content_id, revision_no),
    CONSTRAINT fk_mwd_approval_revision FOREIGN KEY (content_id, revision_no) REFERENCES marketing_workflow_draft_revision(content_id, revision_no),
    CONSTRAINT fk_mwd_approval_task FOREIGN KEY (task_id) REFERENCES marketing_workflow_draft_task(task_id),
    CONSTRAINT fk_mwd_approval_decision FOREIGN KEY (approval_id) REFERENCES marketing_workflow_draft_audit(approval_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
