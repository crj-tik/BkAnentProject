-- 后台同案独审请求的 Auth 原事实。不是已批准、技术票或通用会话；旧审计/权限不变。
CREATE TABLE IF NOT EXISTS auth_hr_review_command (
 case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,version_no BIGINT NOT NULL,
 target_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 request_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 original_request_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 accept_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 reviewer_id BIGINT NOT NULL,reviewer_department BIGINT NOT NULL,
 reviewer_revision BIGINT NOT NULL,reviewer_epoch BIGINT NOT NULL,reviewer_catalog BIGINT NOT NULL,
 reviewer_scope_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 recipient_id BIGINT NOT NULL,recipient_broker BIGINT NOT NULL,
 recipient_revision BIGINT NOT NULL,recipient_epoch BIGINT NOT NULL,recipient_catalog BIGINT NOT NULL,
 original_deadline BIGINT NOT NULL,recorded_epoch BIGINT NOT NULL,original_listing_read BOOLEAN NOT NULL,
 command_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 PRIMARY KEY(case_ref,version_no),UNIQUE(request_id),UNIQUE(command_digest),
 CHECK(version_no>0 AND reviewer_id>0 AND reviewer_department>0 AND recipient_id>0
  AND reviewer_id<>recipient_id AND recipient_broker>0 AND reviewer_revision>=0 AND reviewer_epoch>=0 AND reviewer_catalog>=0
  AND recipient_revision>=0 AND recipient_epoch>=0 AND recipient_catalog>=0
  AND recorded_epoch>0 AND original_deadline>recorded_epoch)
) ENGINE=InnoDB;
