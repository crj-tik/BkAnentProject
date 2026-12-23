-- 仅新增站内经办投影；申请、原稿、旧模式、原 MQ 键和回执不迁移、不写。
ALTER TABLE marketing_hr_bundle_member DROP CHECK ck_mhb_member_kind;
ALTER TABLE marketing_hr_bundle_member ADD CONSTRAINT ck_mhb_member_kind
 CHECK(member_kind IN ('PRIVATE_PNG','DIRECT_SOURCE','STORE_DRAFT','TRADE_DRAFT','SITE_LOSS','V2_PUBLICATION'));

CREATE TABLE IF NOT EXISTS marketing_hr_v2_publication_handler (
  application_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  generation BIGINT NOT NULL,
  case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  case_version BIGINT NOT NULL,
  target_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  member_version CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  company_id BIGINT NOT NULL, original_store BIGINT NOT NULL, author_id BIGINT NOT NULL,
  outgoing_id BIGINT NOT NULL, receiver_id BIGINT NOT NULL, receiver_broker BIGINT NOT NULL,
  origin_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  predecessor CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  member_prepare CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  member_effect CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  PRIMARY KEY(application_id,generation), UNIQUE KEY uq_mhvp_case(application_id,case_ref,case_version),
  UNIQUE KEY uq_mhvp_prepare(member_prepare), UNIQUE KEY uq_mhvp_effect(member_effect),
  KEY ix_mhvp_receiver(receiver_id,application_id),KEY ix_mhvp_case(case_ref,case_version,application_id),
  CONSTRAINT fk_mhvp_source FOREIGN KEY(application_id) REFERENCES marketing_v2_publication_site_origin(application_id),
  CONSTRAINT fk_mhvp_case FOREIGN KEY(case_ref,case_version) REFERENCES marketing_hr_case_version(case_ref,version_no),
  CONSTRAINT ck_mhvp_binding CHECK(generation>0 AND case_version>0 AND company_id>0 AND original_store>0
      AND author_id>0 AND outgoing_id>0 AND receiver_id>0 AND receiver_broker>0 AND outgoing_id<>receiver_id
      AND (generation<>1 OR outgoing_id=author_id))
) ENGINE=InnoDB;
