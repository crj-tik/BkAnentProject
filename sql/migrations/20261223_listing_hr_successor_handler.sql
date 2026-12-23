-- 后续正常交接追加独立业务案，保留首案物理行和以前的受管校验。
CREATE TABLE IF NOT EXISTS listing_hr_successor_handler (
 member_kind VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 stable_id VARCHAR(40) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 version_no BIGINT NOT NULL,
 target_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 member_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 listing_id BIGINT NOT NULL,
 original_actor BIGINT NOT NULL, original_broker BIGINT NOT NULL, original_store BIGINT NOT NULL,
 previous_effect CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 previous_actor BIGINT NOT NULL, previous_broker BIGINT NOT NULL,
 next_actor BIGINT NOT NULL, next_broker BIGINT NOT NULL,
 source_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 prepared_id CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 effect_id CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
 PRIMARY KEY(member_kind,stable_id,case_ref,version_no),
 UNIQUE KEY uk_listing_hr_successor_predecessor(member_kind,stable_id,previous_effect),
 UNIQUE KEY uk_listing_hr_successor_member(case_ref,version_no,member_kind,member_id),
 UNIQUE KEY uk_listing_hr_successor_prepared(prepared_id),
 UNIQUE KEY uk_listing_hr_successor_effect(effect_id),
 KEY ix_listing_hr_successor_actor(next_actor,member_kind,stable_id),
 FOREIGN KEY(listing_id) REFERENCES listing_info(id),
 CHECK(member_kind IN ('REGISTERED_PROPERTY','APPOINTMENT','PENDING_SIGNING','RETURNED_TRANSFER','TRADE_COMPLETION_EVIDENCE')
   AND version_no>0 AND listing_id>0 AND original_actor>0 AND original_broker>0 AND original_store>0
   AND previous_actor>0 AND previous_broker>0 AND next_actor>0 AND next_broker>0 AND previous_actor<>next_actor AND previous_broker<>next_broker)
) ENGINE=InnoDB;
