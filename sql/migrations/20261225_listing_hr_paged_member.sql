-- 真实房源业务成员准备/效果与原页关联；通用页回执不能代替原资源实际持有者回执。
CREATE TABLE IF NOT EXISTS listing_hr_paged_member(
 case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,version_no BIGINT NOT NULL,
 item_ref CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 member_kind VARCHAR(40) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 listing_id BIGINT NOT NULL,member_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 prepared_id CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 effect_id CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
 PRIMARY KEY(case_ref,version_no,item_ref),UNIQUE(case_ref,version_no,member_kind,member_id),
 FOREIGN KEY(case_ref,version_no,item_ref) REFERENCES hr_local_partial_member(case_ref,version_no,item_ref),
 CHECK(version_no>0 AND listing_id>0 AND member_kind IN ('SIGNING_WAITLIST','REGISTERED_PROPERTY','TRADE_COMPLETION_EVIDENCE',
   'APPOINTMENT','RETURNED_TRANSFER','PENDING_SIGNING'))
) ENGINE=InnoDB;
