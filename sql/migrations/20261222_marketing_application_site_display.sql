-- 站内真实展示独立于 MQ；无旧数据回填、无触发器、无默认展示写入。
CREATE TABLE IF NOT EXISTS marketing_v2_publication_site_origin (
 application_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
 company_id BIGINT NOT NULL,author_id BIGINT NOT NULL,original_store BIGINT NOT NULL,original_broker BIGINT NOT NULL,
 accepted_sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 application_task_id VARCHAR(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL UNIQUE,
 FOREIGN KEY(application_id) REFERENCES marketing_v2_publication_application(application_id),
 FOREIGN KEY(application_task_id) REFERENCES marketing_workflow_draft_task(task_id),
 CHECK(company_id>0 AND author_id>0 AND original_store>0 AND original_broker>0)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS marketing_v2_publication_site_display (
 display_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
 application_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL UNIQUE,
 logical_key CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 command_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 command_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 approval_id VARCHAR(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL,
 publisher_id BIGINT NOT NULL, shown_at_ms BIGINT NOT NULL,
 FOREIGN KEY(application_id) REFERENCES marketing_v2_publication_site_origin(application_id),
 INDEX ix_mv2sd_key(logical_key,display_id),
 CHECK(publisher_id>0 AND shown_at_ms>0)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS marketing_v2_publication_site_head (
 logical_key CHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
 display_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL UNIQUE,
 FOREIGN KEY(display_id) REFERENCES marketing_v2_publication_site_display(display_id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS marketing_v2_publication_site_material (
 display_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 position_no INT NOT NULL,
 work_uuid CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 work_version BIGINT NOT NULL,
 source_sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 rendered_sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
 original_grant_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
 FOREIGN KEY(original_grant_id) REFERENCES marketing_publication_work_grant(grant_id),
 PRIMARY KEY(display_id,position_no),UNIQUE(display_id,work_uuid),
 FOREIGN KEY(display_id) REFERENCES marketing_v2_publication_site_display(display_id),
 CHECK(position_no BETWEEN 0 AND 9 AND work_version>0
    AND ((position_no=0 AND rendered_sha256 IS NULL) OR (position_no>0 AND rendered_sha256 IS NOT NULL)))
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS marketing_v2_publication_site_loss (
 loss_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
 display_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, position_no INT NOT NULL,
 loss_grant_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 loss_ms BIGINT NOT NULL, cutoff_ms BIGINT NOT NULL, withdrawn_ms BIGINT NULL,
 UNIQUE(display_id,position_no), KEY ix_mv2sl_open(withdrawn_ms,loss_id),
 FOREIGN KEY(display_id,position_no) REFERENCES marketing_v2_publication_site_material(display_id,position_no),
 FOREIGN KEY(loss_grant_id) REFERENCES marketing_publication_work_grant(grant_id),
 CHECK(loss_ms>0 AND cutoff_ms=loss_ms AND (withdrawn_ms IS NULL OR withdrawn_ms>=loss_ms))
) ENGINE=InnoDB;

-- 仅站内失权完整原证可作为同一旧案整版中的新成员；原回执及截止不回写。
ALTER TABLE marketing_hr_bundle_member DROP CHECK marketing_hr_bundle_member_chk_1;
ALTER TABLE marketing_hr_bundle_member ADD CONSTRAINT ck_mhb_member_kind
 CHECK(member_kind IN ('PRIVATE_PNG','DIRECT_SOURCE','STORE_DRAFT','TRADE_DRAFT','SITE_LOSS'));

CREATE TABLE IF NOT EXISTS marketing_hr_site_loss_handler (
 loss_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
 case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,case_version BIGINT NOT NULL,
 target_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 member_version CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 outgoing_id BIGINT NOT NULL,receiver_id BIGINT NOT NULL,receiver_broker BIGINT NOT NULL,original_store BIGINT NOT NULL,
 original_cutoff_ms BIGINT NOT NULL,member_effect CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL UNIQUE,
 FOREIGN KEY(loss_id) REFERENCES marketing_v2_publication_site_loss(loss_id),
 FOREIGN KEY(case_ref,case_version) REFERENCES marketing_hr_case_version(case_ref,version_no),
 CHECK(case_version>0 AND outgoing_id>0 AND receiver_broker>0 AND original_store>0
    AND receiver_id>0 AND receiver_id<>outgoing_id AND original_cutoff_ms>0)
) ENGINE=InnoDB;
