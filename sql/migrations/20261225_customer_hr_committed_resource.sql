-- 原真实局部效果与原物理记录的责任边。旧父票须全部实际生效后才存在，期间当前读继续禁止。
CREATE TABLE IF NOT EXISTS customer_hr_committed_resource(
 case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,version_no BIGINT NOT NULL,
 resource_kind VARCHAR(12) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,resource_id BIGINT NOT NULL,
 item_ref CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,item_version CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 original_owner BIGINT NOT NULL,original_broker BIGINT NOT NULL,next_owner BIGINT NOT NULL,next_broker BIGINT NOT NULL,
 effect_receipt CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 PRIMARY KEY(case_ref,version_no,resource_kind,resource_id),UNIQUE(effect_receipt),KEY idx_chrc_resource(resource_kind,resource_id),
 FOREIGN KEY(case_ref,version_no) REFERENCES hr_committed_scope(case_ref,version_no),
 FOREIGN KEY(case_ref,version_no,resource_kind,resource_id) REFERENCES customer_hr_partial_prepare_item(case_ref,version_no,resource_kind,resource_id),
 CHECK(resource_kind IN ('PROFILE','INQUIRY','PROJECT') AND resource_id>0 AND original_owner>0 AND original_broker>0
    AND next_owner>0 AND next_broker>0 AND original_owner<>next_owner)
) ENGINE=InnoDB;
