-- 仅隔离原生交接使用：与同一源、人员及回执绑定的私图准备，不是图库管理权限。
CREATE TABLE marketing_hr_private_import_prepare (
 image_uuid CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
 case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, case_version BIGINT NOT NULL,
 target_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 source_version CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 manager_user_id BIGINT NOT NULL, manager_broker_id BIGINT NOT NULL,
 prepared_receipt CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 effect_receipt CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
 FOREIGN KEY(image_uuid) REFERENCES marketing_hr_private_import_origin(image_uuid),
 FOREIGN KEY(case_ref,case_version) REFERENCES marketing_hr_case_version(case_ref,version_no),
 CHECK(case_version>0 AND manager_user_id>0 AND manager_broker_id>0)
) ENGINE=InnoDB;
