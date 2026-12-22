-- 另存于 scripts/verification/fixtures/marketing-hr-private-import-manager.sql，默认迁移不含。
CREATE TABLE marketing_hr_private_import_manager (
 image_uuid CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
 case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,case_version BIGINT NOT NULL,
 target_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, domain_receipt CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 manager_user_id BIGINT NOT NULL,manager_broker_id BIGINT NOT NULL,company_id BIGINT NOT NULL,original_store BIGINT NOT NULL,
 author_user_id BIGINT NOT NULL,private_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 FOREIGN KEY(image_uuid) REFERENCES marketing_hr_private_import_origin(image_uuid),
 CHECK(case_version>0 AND manager_user_id>0 AND manager_broker_id>0 AND company_id>0 AND original_store>0 AND author_user_id>0 AND manager_user_id<>author_user_id)
) ENGINE=InnoDB;
