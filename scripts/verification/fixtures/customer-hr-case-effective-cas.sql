-- 仅隔离实验：仅保存实际经办效果和可见围栏；不回填原范围及权利。
CREATE TABLE customer_hr_case_effect (
 case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, version_no BIGINT NOT NULL,
 target_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, decision_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 source_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, receipt_id CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 applied_seq BIGINT NOT NULL AUTO_INCREMENT, UNIQUE(applied_seq), PRIMARY KEY(case_ref,version_no), UNIQUE(receipt_id), CHECK(version_no>0)
) ENGINE=InnoDB;
CREATE TABLE customer_hr_case_fence (
 case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, version_no BIGINT NOT NULL,
 resource_kind VARCHAR(8) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, resource_id BIGINT NOT NULL,
 original_owner BIGINT NOT NULL, original_broker BIGINT NOT NULL, next_owner BIGINT NOT NULL, next_broker BIGINT NOT NULL,
 PRIMARY KEY(case_ref,version_no,resource_kind,resource_id), KEY ix_chr_case_resource(resource_kind,resource_id),
 FOREIGN KEY(case_ref,version_no) REFERENCES customer_hr_case_effect(case_ref,version_no),
 CHECK(resource_kind IN ('PROFILE','INQUIRY') AND resource_id>0 AND original_owner>0 AND original_broker>0 AND next_owner>0 AND next_broker>0)
) ENGINE=InnoDB;
CREATE TABLE customer_hr_case_prepared (
 case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, version_no BIGINT NOT NULL,
 target_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, approved_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 source_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, local_rows_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 receipt_id CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 PRIMARY KEY(case_ref,version_no), UNIQUE(receipt_id), CHECK(version_no>0)
) ENGINE=InnoDB;
CREATE TABLE customer_hr_case_reservation (
 resource_kind VARCHAR(8) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, resource_id BIGINT NOT NULL,
 case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, version_no BIGINT NOT NULL,
 PRIMARY KEY(resource_kind,resource_id),
 FOREIGN KEY(case_ref,version_no) REFERENCES customer_hr_case_prepared(case_ref,version_no),
 CHECK(resource_kind IN ('PROFILE','INQUIRY') AND resource_id>0)
) ENGINE=InnoDB;
-- 准备即锁精确原经办的原店新增，即使该域真实已结为零事项。
CREATE TABLE customer_hr_scope_actor(actor_id BIGINT NOT NULL PRIMARY KEY) ENGINE=InnoDB;
CREATE TABLE customer_hr_scope_reservation (
 actor_id BIGINT NOT NULL,original_store BIGINT NOT NULL,case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 version_no BIGINT NOT NULL,PRIMARY KEY(actor_id,original_store),UNIQUE(case_ref,version_no),
 FOREIGN KEY(actor_id) REFERENCES customer_hr_scope_actor(actor_id),
 FOREIGN KEY(case_ref,version_no) REFERENCES customer_hr_case_prepared(case_ref,version_no),
 CHECK(actor_id>0 AND original_store>0 AND version_no>0)
) ENGINE=InnoDB;
