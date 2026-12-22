-- 仅隔离原店私有上传来源；不进入产品初始化，不承接权限。
CREATE TABLE marketing_hr_private_import_origin (
 image_uuid CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
 company_id BIGINT NOT NULL,original_store_id BIGINT NOT NULL,original_author_id BIGINT NOT NULL,original_broker_id BIGINT NOT NULL,
 submitted_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 sanitized_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 ingress_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 signed_scope_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 CONSTRAINT uq_mhpio_ingress UNIQUE (ingress_digest),
 CONSTRAINT fk_mhpio_original FOREIGN KEY (image_uuid) REFERENCES marketing_private_image_import(image_uuid),
 CONSTRAINT ck_mhpio_exact CHECK (company_id>0 AND original_store_id>0 AND original_author_id>0 AND original_broker_id>0),
 KEY ix_mhpio_author(original_author_id,image_uuid)
) ENGINE=InnoDB;
