-- 仅新案已核验版本的参与者可读投影；不签收、不回写归档或业务归属。
CREATE TABLE IF NOT EXISTS marketing_handoff_participant_cut (
    assignment_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    department_id BIGINT NOT NULL,
    archive_version BIGINT NOT NULL,
    assignment_version BIGINT NOT NULL,
    duty_version BIGINT NOT NULL,
    company_id BIGINT NOT NULL,
    outgoing_id BIGINT NOT NULL,
    receiver_id BIGINT NOT NULL,
    original_store_id BIGINT NOT NULL,
    original_membership_id BIGINT NOT NULL,
    original_mapping_version BIGINT NOT NULL,
    original_business_store_id BIGINT NOT NULL,
    original_business_date DATE NOT NULL,
    archive_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    auth_read_witness CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    projection_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    opaque_items MEDIUMTEXT NOT NULL,
    sealed_at TIMESTAMP(6) NOT NULL,
    PRIMARY KEY (assignment_ref,department_id,archive_version),
    CONSTRAINT fk_mhpc_joint_cut FOREIGN KEY (assignment_ref,department_id,archive_version)
        REFERENCES marketing_handoff_joint_cut(assignment_ref,department_id,cut_version),
    CONSTRAINT ck_mhpc_scope CHECK (company_id>0 AND department_id>0 AND archive_version>0 AND assignment_version>0
        AND duty_version>0 AND outgoing_id>0 AND receiver_id>0 AND outgoing_id<>receiver_id
        AND original_store_id>0 AND original_store_id<>department_id AND original_membership_id>0
        AND original_mapping_version>0 AND original_business_store_id>0),
    CONSTRAINT ck_mhpc_projection CHECK (OCTET_LENGTH(opaque_items) BETWEEN 129 AND 8319)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
