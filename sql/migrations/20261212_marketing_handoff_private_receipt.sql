-- 仅登记私图交接事项授权和签收，不保存原图、不授予访问和处置。
CREATE TABLE IF NOT EXISTS marketing_handoff_private_receipt (
    permit_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    assignment_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    department_id BIGINT NOT NULL,
    cut_version BIGINT NOT NULL,
    assignment_version BIGINT NOT NULL,
    duty_version BIGINT NOT NULL,
    receiver_id BIGINT NOT NULL,
    image_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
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
    CONSTRAINT uq_mhpr_item UNIQUE (assignment_ref,department_id,cut_version,image_ref),
    CONSTRAINT uq_mhpr_request UNIQUE (receiver_id,request_key),
    CONSTRAINT uq_mhpr_receipt UNIQUE (receipt_ref),
    CONSTRAINT fk_mhpr_cut FOREIGN KEY (assignment_ref,department_id,cut_version)
        REFERENCES marketing_handoff_joint_cut(assignment_ref,department_id,cut_version),
    CONSTRAINT ck_mhpr_period CHECK (issued_at<expires_at AND
        (revoked_at IS NULL OR revoked_at>=issued_at) AND
        (received_at IS NULL OR (received_at>=issued_at AND received_at<expires_at))),
    CONSTRAINT ck_mhpr_pairs CHECK ((revoked_by IS NULL) = (revoked_at IS NULL)
        AND (request_key IS NULL) = (receipt_ref IS NULL) AND (receipt_ref IS NULL) = (received_at IS NULL)),
    CONSTRAINT ck_mhpr_actor CHECK (receiver_id>0 AND issued_by>0 AND issued_by<>receiver_id
        AND (revoked_by IS NULL OR (revoked_by>0 AND revoked_by<>receiver_id))
        AND assignment_version>0 AND duty_version>0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
