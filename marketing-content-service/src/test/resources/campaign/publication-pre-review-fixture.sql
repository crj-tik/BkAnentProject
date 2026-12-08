CREATE TABLE marketing_workflow_draft (
    content_id VARCHAR(40) PRIMARY KEY,
    owner_user_id BIGINT NOT NULL,
    current_revision BIGINT NOT NULL
);

ALTER TABLE marketing_workflow_draft_approval ADD owner_user_id BIGINT;
ALTER TABLE marketing_workflow_draft_approval ADD task_id VARCHAR(128);

CREATE TABLE marketing_workflow_draft_task (
    task_id VARCHAR(128) PRIMARY KEY,
    owner_user_id BIGINT NOT NULL,
    action_name VARCHAR(80) NOT NULL,
    initial_request_json CLOB NOT NULL,
    stage VARCHAR(24) NOT NULL
);

CREATE TABLE marketing_draft_image_publication (
    image_uuid VARCHAR(36) PRIMARY KEY,
    image_revision BIGINT NOT NULL,
    image_hash CHAR(64) NOT NULL
);

CREATE TABLE marketing_draft_image_selection (
    draft_content_id VARCHAR(40) NOT NULL,
    draft_revision_no BIGINT NOT NULL,
    image_uuid VARCHAR(36) NOT NULL,
    selected_image_revision BIGINT NOT NULL,
    selected_image_hash CHAR(64) NOT NULL,
    selected_by BIGINT NOT NULL,
    selected_at TIMESTAMP(6) NOT NULL,
    PRIMARY KEY (draft_content_id, draft_revision_no, image_uuid)
);

CREATE TABLE marketing_publication_library_share_withdrawal (
    withdrawal_id VARCHAR(36) PRIMARY KEY,
    image_uuid VARCHAR(36) NOT NULL,
    withdrawn_at TIMESTAMP(6) NOT NULL
);
