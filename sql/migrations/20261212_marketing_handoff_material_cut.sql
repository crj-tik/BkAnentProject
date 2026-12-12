-- 只存可回读的素材证据，不是未结业务清单、签收、移交或权限授予。
CREATE TABLE IF NOT EXISTS marketing_handoff_material_cut (
    assignment_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    cut_version BIGINT NOT NULL,
    assignment_version BIGINT NOT NULL,
    duty_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    duty_version BIGINT NOT NULL,
    company_id BIGINT NOT NULL,
    outgoing_user_id BIGINT NOT NULL,
    receiver_user_id BIGINT NOT NULL,
    receiver_broker_id BIGINT NOT NULL,
    item_count SMALLINT NOT NULL,
    item_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    item_json MEDIUMTEXT NOT NULL,
    observed_at TIMESTAMP(6) NOT NULL,
    PRIMARY KEY (assignment_ref,cut_version),
    CONSTRAINT ck_mhmc_versions CHECK (cut_version>0 AND assignment_version>0 AND duty_version>0),
    CONSTRAINT ck_mhmc_subject CHECK (company_id>0 AND outgoing_user_id>0 AND receiver_user_id>0
        AND outgoing_user_id<>receiver_user_id AND receiver_broker_id>0),
    CONSTRAINT ck_mhmc_items CHECK (item_count BETWEEN 0 AND 500 AND OCTET_LENGTH(item_json) BETWEEN 2 AND 262144)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
