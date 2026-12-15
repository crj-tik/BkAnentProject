-- 专项待人工确认仅收讫，不更新原发布工作或原交接卷。
CREATE TABLE marketing_handoff_prepare_supplement_receipt (
    item_kind VARCHAR(24) NOT NULL CHECK (item_kind='PREPARE_WAIT'),
    company_id BIGINT NOT NULL,
    department_id BIGINT NOT NULL,
    outgoing_id BIGINT NOT NULL,
    receiver_id BIGINT NOT NULL,
    reviewer_id BIGINT NOT NULL,
    assignment_ref CHAR(36) NOT NULL,
    assignment_version BIGINT NOT NULL,
    duty_version BIGINT NOT NULL,
    archive_version BIGINT NOT NULL,
    cut_digest CHAR(64) NOT NULL,
    supplement_version CHAR(64) NOT NULL,
    item_ref CHAR(64) NOT NULL,
    item_version CHAR(64) NOT NULL,
    request_key VARBINARY(96) NOT NULL,
    command_digest CHAR(64) NOT NULL,
    receipt_ref CHAR(36) NOT NULL PRIMARY KEY,
    received_at TIMESTAMP NOT NULL,
    CONSTRAINT chk_prepare_supplement_distinct CHECK (outgoing_id <> receiver_id AND reviewer_id <> receiver_id AND reviewer_id <> outgoing_id),
    CONSTRAINT uq_prepare_supplement_intent UNIQUE (company_id,receiver_id,request_key),
    CONSTRAINT uq_prepare_supplement_item UNIQUE (assignment_ref,department_id,archive_version,supplement_version,item_ref)
);
