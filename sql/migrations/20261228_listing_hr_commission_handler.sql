CREATE TABLE IF NOT EXISTS listing_hr_commission_handler (
    commission_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    listing_id BIGINT NOT NULL,
    case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    version_no BIGINT NOT NULL,
    target_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    previous_actor BIGINT NOT NULL,
    previous_broker BIGINT NOT NULL,
    next_actor BIGINT NOT NULL,
    next_broker BIGINT NOT NULL,
    original_store BIGINT NOT NULL,
    predecessor CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    source_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    prepared_id CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    effect_id CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    PRIMARY KEY(commission_id,case_ref,version_no),
    UNIQUE KEY uq_commission_hr_predecessor(commission_id,predecessor),
    UNIQUE KEY uq_commission_hr_prepare(prepared_id),
    UNIQUE KEY uq_commission_hr_effect(effect_id),
    KEY ix_commission_hr_current (next_actor,commission_id),
    CONSTRAINT fk_commission_hr_entry FOREIGN KEY(commission_id) REFERENCES listing_commission_side(commission_id),
    CHECK (version_no>0 AND original_store>0 AND previous_actor>0 AND previous_broker>0 AND next_actor>0 AND next_broker>0
         AND previous_actor<>next_actor)
) ENGINE=InnoDB;

-- 共用原交接页、中央签名及聚合协议；独立成员关联保留旧表已验证的类型约束和全部历史。
CREATE TABLE IF NOT EXISTS listing_hr_commission_page_member (
 case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 version_no BIGINT NOT NULL,
 item_ref CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 member_kind VARCHAR(40) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 listing_id BIGINT NOT NULL,
 member_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 prepared_id CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 effect_id CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
 PRIMARY KEY(case_ref,version_no,item_ref),
 UNIQUE KEY uq_commission_hr_page_member(case_ref,version_no,member_kind,member_id),
 CONSTRAINT fk_commission_hr_page FOREIGN KEY(case_ref,version_no,item_ref)
   REFERENCES hr_local_partial_member(case_ref,version_no,item_ref),
 CONSTRAINT fk_commission_hr_member FOREIGN KEY(member_id,case_ref,version_no)
   REFERENCES listing_hr_commission_handler(commission_id,case_ref,version_no),
 CHECK(version_no>0 AND listing_id>0 AND member_kind='COMMISSION_SIDE')
) ENGINE=InnoDB;

-- 办结时只记录本笔、本侧已由中央确认的原交易经办证；保留冻结原经纪和原业绩店。
CREATE TABLE IF NOT EXISTS listing_hr_commission_origin_handler (
 commission_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 source_kind VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 prior_case CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 prior_version BIGINT NOT NULL,
 prior_effect CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 source_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 next_actor BIGINT NOT NULL,
 next_broker BIGINT NOT NULL,
 PRIMARY KEY(commission_id,source_kind),
 KEY ix_commission_origin_handler(next_actor,next_broker,commission_id),
 CONSTRAINT fk_commission_origin_side FOREIGN KEY(commission_id) REFERENCES listing_commission_side(commission_id),
 CHECK(source_kind IN ('UNSIGNED_SIGNING','PENDING_SIGNING','RETURNED_SIGNING','RETURNED_TRANSFER') AND prior_version>0 AND next_actor>0 AND next_broker>0)
) ENGINE=InnoDB;
