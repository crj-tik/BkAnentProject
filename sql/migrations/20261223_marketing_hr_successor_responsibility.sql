-- 原件历史不改；后续同一标准交接以独立案和单一当前指针承接前案。
CREATE TABLE IF NOT EXISTS marketing_hr_successor_transition (
    resource_kind VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    resource_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    case_version BIGINT NOT NULL,
    target_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    source_version CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    company_id BIGINT NOT NULL,original_store BIGINT NOT NULL,original_actor BIGINT NOT NULL,
    outgoing_user BIGINT NOT NULL,receiver_user BIGINT NOT NULL,receiver_broker BIGINT NOT NULL,
    resource_evidence CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    generation BIGINT NOT NULL,
    prev_case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    prev_case_version BIGINT NOT NULL,
    prev_target_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    prev_member_effect CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    member_prepare CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    member_effect CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    PRIMARY KEY(resource_kind,resource_id,case_ref,case_version),
    UNIQUE(member_prepare),UNIQUE(member_effect),
    FOREIGN KEY(case_ref,case_version) REFERENCES marketing_hr_case_version(case_ref,version_no),
    FOREIGN KEY(prev_case_ref,prev_case_version) REFERENCES marketing_hr_case_version(case_ref,version_no),
    CHECK(generation>1 AND case_version>0 AND prev_case_version>0 AND company_id>0 AND original_store>0
        AND original_actor>0 AND outgoing_user>0 AND receiver_user>0 AND receiver_broker>0 AND outgoing_user<>receiver_user
        AND case_ref<>prev_case_ref AND resource_kind IN ('PRIVATE_PNG','DIRECT_SOURCE','STORE_DRAFT','TRADE_DRAFT','SITE_LOSS'))
) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS marketing_hr_successor_head (
    resource_kind VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    resource_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    generation BIGINT NOT NULL,
    case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    case_version BIGINT NOT NULL,
    PRIMARY KEY(resource_kind,resource_id),
    FOREIGN KEY(resource_kind,resource_id,case_ref,case_version)
        REFERENCES marketing_hr_successor_transition(resource_kind,resource_id,case_ref,case_version),
    CHECK(generation>1)
) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS marketing_hr_successor_direct_fact (
    resource_kind VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    image_uuid VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    case_version BIGINT NOT NULL,publication_id VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
    source_kind VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    source_revision BIGINT NOT NULL,parent_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    PRIMARY KEY(image_uuid,case_ref,case_version),
    FOREIGN KEY(resource_kind,image_uuid,case_ref,case_version)
        REFERENCES marketing_hr_successor_transition(resource_kind,resource_id,case_ref,case_version),
    CHECK(resource_kind='DIRECT_SOURCE' AND source_revision>0
       AND ((source_kind IN ('ORIGINAL_DRAFT','DERIVATIVE_DRAFT') AND publication_id IS NULL)
         OR (source_kind IN ('ORIGINAL','DERIVATIVE') AND publication_id IS NOT NULL)))
) ENGINE=InnoDB;
