-- 用户已提交原独审请求但四域当前源尚待复核。仅存真实Auth待核命令回执，不产生已批准或实际办结。
CREATE TABLE IF NOT EXISTS marketing_hr_case_review_pending (
 case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 version_no BIGINT NOT NULL,target_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 request_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,actor_id BIGINT NOT NULL,
 recipient_accept_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 command_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 command_recorded BIGINT NOT NULL,command_deadline BIGINT NOT NULL,
 receipt_issued BIGINT NOT NULL,receipt_expires BIGINT NOT NULL,receipt_key_id VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 receipt_signature VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 status VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 invalidated_reason VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NULL,
 withdrawn_permission VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NULL,
 invalidation_request MEDIUMTEXT NULL,invalidation_evidence MEDIUMTEXT NULL,
 PRIMARY KEY(case_ref,version_no),UNIQUE(request_id),UNIQUE(command_digest),
 FOREIGN KEY(case_ref,version_no) REFERENCES marketing_hr_case_version(case_ref,version_no),
 CHECK(version_no>0 AND actor_id>0 AND command_recorded>0 AND command_deadline>command_recorded
    AND receipt_issued>=command_recorded AND receipt_expires>receipt_issued AND receipt_expires<=command_deadline
    AND status IN ('PENDING','STALE','AUTH_INVALIDATED','CANCELLED','VERIFIED')),
 CHECK((invalidated_reason IS NULL AND withdrawn_permission IS NULL AND invalidation_request IS NULL AND invalidation_evidence IS NULL)
       OR (status='AUTH_INVALIDATED' AND invalidated_reason IN ('DEADLINE_EXPIRED','PERMISSION_WITHDRAWN','AUTH_CONTEXT_CHANGED')
           AND invalidation_request IS NOT NULL AND invalidation_evidence IS NOT NULL
           AND ((invalidated_reason='PERMISSION_WITHDRAWN' AND withdrawn_permission='marketing.handoff.finalize')
             OR (invalidated_reason<>'PERMISSION_WITHDRAWN' AND withdrawn_permission IS NULL))))
) ENGINE=InnoDB;
