-- 本域真实资源效果与原清单成员分离：同一直接图片的素材、原权利两条证据不得重复转责。
CREATE TABLE IF NOT EXISTS marketing_hr_paged_resource (
 case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,version_no BIGINT NOT NULL,
 resource_kind VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,resource_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 member_version CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,member_prepare CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 member_effect CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,original_revision BIGINT NULL,first_item_ref CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 PRIMARY KEY(case_ref,version_no,resource_kind,resource_id),
 FOREIGN KEY(case_ref,version_no) REFERENCES hr_committed_scope(case_ref,version_no),
 CHECK(version_no>0 AND (original_revision IS NULL OR original_revision>0)
     AND resource_kind IN ('PRIVATE_PNG','DIRECT_SOURCE','STORE_DRAFT','TRADE_DRAFT','SITE_LOSS','V2_PUBLICATION'))
) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS marketing_hr_paged_member (
 case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,version_no BIGINT NOT NULL,item_ref CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 item_version CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 resource_kind VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,resource_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 page_effect CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 PRIMARY KEY(case_ref,version_no,item_ref),
 FOREIGN KEY(case_ref,version_no,item_ref) REFERENCES hr_local_partial_member(case_ref,version_no,item_ref),
 FOREIGN KEY(case_ref,version_no,resource_kind,resource_id) REFERENCES marketing_hr_paged_resource(case_ref,version_no,resource_kind,resource_id)
) ENGINE=InnoDB;
