-- 同案域盘点技术任务，仅受理/处理中/完整证据或明确失败状态；不替代审批、准备或业务回执。
CREATE TABLE IF NOT EXISTS hr_local_source_task (
 capture_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
 case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,version_no BIGINT NOT NULL,
 target_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 user_request CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 command_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 attempt_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 domain_name VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 mode_name VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,status VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 source_root CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,page_count INT NOT NULL,
 failure_code VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NULL,created_epoch BIGINT NOT NULL,updated_epoch BIGINT NOT NULL,
 KEY ix_hr_local_source_task_case(case_ref,version_no,capture_id),
 CHECK(version_no>0 AND created_epoch>0 AND updated_epoch>=created_epoch
   AND domain_name IN ('CUSTOMER','LISTING','MARKETING','AGENT')
   AND mode_name IN ('SOURCE_RECHECK','PREPARE_RECHECK','FINAL_RECHECK')
   AND status IN ('ACCEPTED','RUNNING','CAPTURED','FAILED','INTERRUPTED')
   AND ((status='CAPTURED' AND source_root IS NOT NULL AND page_count>0) OR (status<>'CAPTURED' AND source_root IS NULL AND page_count=0))
   AND ((status IN ('FAILED','INTERRUPTED') AND failure_code IS NOT NULL) OR (status NOT IN ('FAILED','INTERRUPTED') AND failure_code IS NULL)))
) ENGINE=InnoDB;
