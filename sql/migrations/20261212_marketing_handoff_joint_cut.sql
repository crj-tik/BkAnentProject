-- 单独留存部分联合盘点，始终不是全量未结证明，也不能据此签收或移权。
CREATE TABLE IF NOT EXISTS marketing_handoff_joint_cut (
    assignment_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    department_id BIGINT NOT NULL,
    cut_version BIGINT NOT NULL,
    evidence_json TEXT NOT NULL,
    item_json MEDIUMTEXT NOT NULL,
    item_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    observed_at TIMESTAMP(6) NOT NULL,
    PRIMARY KEY (assignment_ref,department_id,cut_version),
    CONSTRAINT ck_mhjc_scope CHECK (department_id>0 AND cut_version>0),
    CONSTRAINT ck_mhjc_payload CHECK (OCTET_LENGTH(evidence_json) BETWEEN 2 AND 4096
        AND OCTET_LENGTH(item_json) BETWEEN 2 AND 4194304)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
