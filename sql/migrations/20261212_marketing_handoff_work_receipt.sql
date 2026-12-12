-- 待审稿和站内失权仅收讫，独立于已有私图许可，不复制正文和处置数据。
CREATE TABLE IF NOT EXISTS marketing_handoff_work_receipt (
    permit_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    assignment_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    department_id BIGINT NOT NULL,
    cut_version BIGINT NOT NULL,
    assignment_version BIGINT NOT NULL,
    duty_version BIGINT NOT NULL,
    receiver_id BIGINT NOT NULL,
    item_kind VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    work_ref VARCHAR(40) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    item_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    issued_by BIGINT NOT NULL,
    issued_at TIMESTAMP(6) NOT NULL,
    expires_at TIMESTAMP(6) NOT NULL,
    revoked_by BIGINT NULL,
    revoked_at TIMESTAMP(6) NULL,
    request_key VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NULL,
    receipt_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
    received_at TIMESTAMP(6) NULL,
    PRIMARY KEY (permit_ref),
    CONSTRAINT uq_mhwr_item UNIQUE (assignment_ref,department_id,cut_version,item_kind,work_ref),
    CONSTRAINT uq_mhwr_request UNIQUE (receiver_id,request_key),
    CONSTRAINT uq_mhwr_receipt UNIQUE (receipt_ref),
    CONSTRAINT fk_mhwr_cut FOREIGN KEY (assignment_ref,department_id,cut_version)
        REFERENCES marketing_handoff_joint_cut(assignment_ref,department_id,cut_version),
    CONSTRAINT ck_mhwr_kind CHECK (item_kind IN ('TRADE_DRAFT','SITE_LOSS')),
    CONSTRAINT ck_mhwr_period CHECK (issued_at<expires_at AND
        (revoked_at IS NULL OR revoked_at>=issued_at) AND
        (received_at IS NULL OR (received_at>=issued_at AND received_at<expires_at))),
    CONSTRAINT ck_mhwr_pairs CHECK ((revoked_by IS NULL) = (revoked_at IS NULL)
        AND (request_key IS NULL) = (receipt_ref IS NULL) AND (receipt_ref IS NULL) = (received_at IS NULL)),
    CONSTRAINT ck_mhwr_actor CHECK (receiver_id>0 AND issued_by>0 AND issued_by<>receiver_id
        AND (revoked_by IS NULL OR (revoked_by>0 AND revoked_by<>receiver_id))
        AND assignment_version>0 AND duty_version>0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
