-- 仅隔离回环次数据库；不到账本之外的人员或业务实体。
CREATE TABLE marketing_hr_handoff_request (
 caller VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 external_request_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 body_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 reason_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 company_id BIGINT NOT NULL, kind VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 outgoing_user_id BIGINT NOT NULL, proposed_receiver_user_id BIGINT NOT NULL,
 case_state VARCHAR(40) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, registered_ms BIGINT NOT NULL,
 PRIMARY KEY(caller,external_request_id), UNIQUE(case_ref),
 CONSTRAINT ck_hr_handoff_intake CHECK(caller='hr-system' AND company_id>0 AND outgoing_user_id>0 AND proposed_receiver_user_id>0
 AND outgoing_user_id<>proposed_receiver_user_id AND kind IN ('TRANSFER','RESIGNATION') AND case_state='PENDING_SOURCE_VERIFICATION' AND registered_ms>0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
CREATE TABLE marketing_hr_handoff_nonce (
 caller VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, key_id VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 nonce_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, expires_epoch BIGINT NOT NULL,
 PRIMARY KEY(caller,key_id,nonce_digest),
 CONSTRAINT ck_hr_handoff_nonce CHECK(caller='hr-system' AND expires_epoch>0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
