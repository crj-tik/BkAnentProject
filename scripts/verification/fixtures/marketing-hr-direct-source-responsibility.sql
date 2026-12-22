-- 仅营销 4.7 隔离候选，不参与正常启动迁移。
CREATE TABLE marketing_hr_direct_source_responsibility (
 image_uuid VARCHAR(36) NOT NULL PRIMARY KEY, publication_id VARCHAR(36) NULL,
 case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, case_version BIGINT NOT NULL,
 target_digest CHAR(64) NOT NULL, source_version CHAR(64) NOT NULL, parent_hash CHAR(64) NOT NULL,
 company_id BIGINT NOT NULL, original_store BIGINT NOT NULL, author_user BIGINT NOT NULL,
 manager_user BIGINT NOT NULL, manager_broker BIGINT NOT NULL,
 prepared_receipt CHAR(64) NOT NULL, effect_receipt CHAR(64) NULL,
 source_kind VARCHAR(16) NOT NULL DEFAULT 'DERIVATIVE', source_revision BIGINT NOT NULL DEFAULT 1,
 CHECK(source_revision>0 AND (
       (source_kind IN ('ORIGINAL','DERIVATIVE') AND publication_id IS NOT NULL)
    OR (source_kind IN ('ORIGINAL_DRAFT','DERIVATIVE_DRAFT') AND publication_id IS NULL))),
 FOREIGN KEY(case_ref,case_version) REFERENCES marketing_hr_case_version(case_ref,version_no),
 CHECK(case_version>0 AND company_id>0 AND original_store>0 AND author_user>0
   AND manager_user>0 AND manager_broker>0 AND author_user<>manager_user)
) ENGINE=InnoDB;
CREATE TABLE marketing_hr_direct_source_decision (
 decision_id VARCHAR(36) NOT NULL PRIMARY KEY,image_uuid VARCHAR(36) NOT NULL,
 publication_id VARCHAR(36) NOT NULL,effect_receipt CHAR(64) NOT NULL,decided_by BIGINT NOT NULL,
 FOREIGN KEY(image_uuid) REFERENCES marketing_hr_direct_source_responsibility(image_uuid),
 FOREIGN KEY(decision_id) REFERENCES marketing_derivative_decision(decision_id)
) ENGINE=InnoDB;
