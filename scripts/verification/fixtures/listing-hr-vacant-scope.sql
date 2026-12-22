-- 仅隔离候选：业务准入元数据、原店占位和确证空域的回执，历史不补写。
CREATE TABLE listing_hr_scope_actor_lock(actor_id BIGINT NOT NULL PRIMARY KEY) ENGINE=InnoDB;
CREATE TABLE listing_hr_scope_admission (
 kind VARCHAR(32) NOT NULL,entry_id VARCHAR(40) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 actor_id BIGINT NOT NULL,company_id BIGINT NOT NULL,original_store BIGINT NOT NULL,authority_digest CHAR(64) NOT NULL,
 PRIMARY KEY(kind,entry_id),KEY ix_listing_hr_scope_actor(actor_id,company_id,original_store),
 CHECK(actor_id>0 AND company_id>0 AND original_store>0)
) ENGINE=InnoDB;
CREATE TABLE listing_hr_scope_reservation (
 actor_id BIGINT NOT NULL,company_id BIGINT NOT NULL,original_store BIGINT NOT NULL,case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 version_no BIGINT NOT NULL,target_digest CHAR(64) NOT NULL,prepare_digest CHAR(64) NOT NULL,
 PRIMARY KEY(actor_id,company_id,original_store),UNIQUE(case_ref,version_no),
 FOREIGN KEY(actor_id) REFERENCES listing_hr_scope_actor_lock(actor_id)
) ENGINE=InnoDB;
CREATE TABLE listing_hr_vacant_receipt (
 case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,version_no BIGINT NOT NULL,
 binding_digest CHAR(64) NOT NULL,source_digest CHAR(64) NOT NULL,approved_digest CHAR(64) NOT NULL,
 recipient_broker BIGINT NOT NULL,prepare_digest CHAR(64) NOT NULL,effect_digest CHAR(64) NULL,
 prepared_ms BIGINT NOT NULL DEFAULT 0,
 PRIMARY KEY(case_ref,version_no),UNIQUE(prepare_digest),UNIQUE(effect_digest)
) ENGINE=InnoDB;
