-- 补充清单的仅收讫台账，不回写旧归档，也不产生处置或交接生效。
CREATE TABLE marketing_handoff_customer_supplement_receipt (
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
    CONSTRAINT chk_customer_supplement_distinct CHECK (outgoing_id <> receiver_id AND reviewer_id <> receiver_id AND reviewer_id <> outgoing_id),
    CONSTRAINT uq_customer_supplement_intent UNIQUE (company_id,receiver_id,request_key),
    CONSTRAINT uq_customer_supplement_item UNIQUE (assignment_ref,department_id,archive_version,supplement_version,item_ref)
);
