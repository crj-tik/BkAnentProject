-- 4.7 的版本化受管存储。只创建空表，不安装触发器、过程、授权或历史补录，不启用业务能力。
CREATE TABLE IF NOT EXISTS customer_hr_creation_coverage (
    item_kind VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    resource_id BIGINT NOT NULL,
    profile_id BIGINT NOT NULL,
    inquiry_id BIGINT NULL,
    company_id BIGINT NULL,
    operation_actor_id BIGINT NOT NULL,
    asset_owner_at_create BIGINT NULL,
    original_store_id BIGINT NULL,
    ingress_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    source_primary_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    source_secondary_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    recorded_ms BIGINT NOT NULL,
    PRIMARY KEY(item_kind,resource_id),
    KEY idx_chr_creation_actor(operation_actor_id,item_kind,resource_id),
    KEY idx_chr_creation_owner(asset_owner_at_create,item_kind,resource_id),
    CONSTRAINT fk_chr_creation_profile FOREIGN KEY(profile_id) REFERENCES customer_profile(id),
    CONSTRAINT fk_chr_creation_inquiry FOREIGN KEY(inquiry_id) REFERENCES customer_listing_inquiry(id),
    CONSTRAINT chk_chr_creation_kind CHECK (profile_id>0 AND resource_id>0 AND operation_actor_id>0 AND recorded_ms>0 AND
      ((item_kind='PROFILE' AND resource_id=profile_id AND inquiry_id IS NULL) OR
       (item_kind='INQUIRY' AND inquiry_id IS NOT NULL AND resource_id=inquiry_id))),
    CONSTRAINT chk_chr_creation_source CHECK (
      (original_store_id IS NULL AND source_primary_digest IS NULL AND source_secondary_digest IS NULL) OR
      (original_store_id IS NOT NULL AND original_store_id>0 AND company_id IS NOT NULL AND company_id>0
       AND asset_owner_at_create IS NOT NULL AND asset_owner_at_create=operation_actor_id AND ingress_digest IS NOT NULL
       AND source_primary_digest IS NOT NULL AND source_secondary_digest IS NOT NULL))
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS customer_hr_lifecycle_event (
 event_id BIGINT AUTO_INCREMENT PRIMARY KEY,
 item_kind VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 resource_id BIGINT NOT NULL,
 edge VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 before_profile_id BIGINT NULL,before_owner BIGINT NULL,before_broker BIGINT NULL,before_deleted INT NULL,
 before_status VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NULL,
 after_profile_id BIGINT NULL,after_owner BIGINT NULL,after_broker BIGINT NULL,after_deleted INT NULL,
 after_status VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NULL,
 KEY ix_chr_life_resource(item_kind,resource_id,event_id), KEY ix_chr_life_before(before_owner,item_kind,resource_id),
 KEY ix_chr_life_after(after_owner,item_kind,resource_id),
 CONSTRAINT ck_chr_life_event CHECK (resource_id>0 AND item_kind IN ('PROFILE','INQUIRY') AND edge IN ('CREATED','CHANGED','REMOVED'))
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS customer_hr_lifecycle_terminal (
 event_id BIGINT PRIMARY KEY,
 item_kind VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 resource_id BIGINT NOT NULL,company_id BIGINT NOT NULL,original_store_id BIGINT NOT NULL,
 actor_user_id BIGINT NOT NULL,broker_id BIGINT NOT NULL,
 ingress_body_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 signed_scope_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 UNIQUE KEY uq_chr_terminal_resource(item_kind,resource_id),
 CONSTRAINT fk_chr_terminal_event FOREIGN KEY(event_id) REFERENCES customer_hr_lifecycle_event(event_id),
 CONSTRAINT ck_chr_terminal_exact CHECK (resource_id>0 AND company_id>0 AND original_store_id>0 AND actor_user_id>0 AND broker_id>0)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS customer_hr_case_effect (
 case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, version_no BIGINT NOT NULL,
 target_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, decision_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 source_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, receipt_id CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 applied_seq BIGINT NOT NULL AUTO_INCREMENT, UNIQUE(applied_seq), PRIMARY KEY(case_ref,version_no), UNIQUE(receipt_id), CHECK(version_no>0)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS customer_hr_case_fence (
 case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, version_no BIGINT NOT NULL,
 resource_kind VARCHAR(8) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, resource_id BIGINT NOT NULL,
 original_owner BIGINT NOT NULL, original_broker BIGINT NOT NULL, next_owner BIGINT NOT NULL, next_broker BIGINT NOT NULL,
 PRIMARY KEY(case_ref,version_no,resource_kind,resource_id), KEY ix_chr_case_resource(resource_kind,resource_id),
 FOREIGN KEY(case_ref,version_no) REFERENCES customer_hr_case_effect(case_ref,version_no),
 CHECK(resource_kind IN ('PROFILE','INQUIRY') AND resource_id>0 AND original_owner>0 AND original_broker>0 AND next_owner>0 AND next_broker>0)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS customer_hr_case_prepared (
 case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, version_no BIGINT NOT NULL,
 target_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, approved_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 source_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, local_rows_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 receipt_id CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 PRIMARY KEY(case_ref,version_no), UNIQUE(receipt_id), CHECK(version_no>0)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS customer_hr_case_reservation (
 resource_kind VARCHAR(8) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, resource_id BIGINT NOT NULL,
 case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, version_no BIGINT NOT NULL,
 PRIMARY KEY(resource_kind,resource_id),
 FOREIGN KEY(case_ref,version_no) REFERENCES customer_hr_case_prepared(case_ref,version_no),
 CHECK(resource_kind IN ('PROFILE','INQUIRY') AND resource_id>0)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS customer_hr_scope_actor(actor_id BIGINT NOT NULL PRIMARY KEY) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS customer_hr_scope_reservation (
 actor_id BIGINT NOT NULL,original_store BIGINT NOT NULL,case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 version_no BIGINT NOT NULL,PRIMARY KEY(actor_id,original_store),UNIQUE(case_ref,version_no),
 FOREIGN KEY(actor_id) REFERENCES customer_hr_scope_actor(actor_id),
 FOREIGN KEY(case_ref,version_no) REFERENCES customer_hr_case_prepared(case_ref,version_no),
 CHECK(actor_id>0 AND original_store>0 AND version_no>0)
) ENGINE=InnoDB;
