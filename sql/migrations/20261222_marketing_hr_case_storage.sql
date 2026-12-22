-- 4.7 的版本化受管存储。只创建空表，不安装触发器、过程、授权或历史补录，不启用业务能力。
CREATE TABLE IF NOT EXISTS marketing_hr_handoff_request (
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

CREATE TABLE IF NOT EXISTS marketing_hr_handoff_nonce (
 caller VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, key_id VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 nonce_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, expires_epoch BIGINT NOT NULL,
 PRIMARY KEY(caller,key_id,nonce_digest),
 CONSTRAINT ck_hr_handoff_nonce CHECK(caller='hr-system' AND expires_epoch>0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS marketing_hr_case_version (
 case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, version_no BIGINT NOT NULL, original_store_id BIGINT NOT NULL,
 manifest_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, manifest MEDIUMTEXT CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 phase VARCHAR(28) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 PRIMARY KEY(case_ref,version_no), FOREIGN KEY(case_ref) REFERENCES marketing_hr_handoff_request(case_ref),
 CHECK(version_no>0 AND original_store_id>0 AND phase IN ('FROZEN','ACCEPTED','APPROVED','REJECTED','STALE','APPLYING','COMPLETE'))
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS marketing_hr_case_user_action (
 case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, version_no BIGINT NOT NULL,
 action_name VARCHAR(30) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, actor_id BIGINT NOT NULL,
 request_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, action_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 auth_wire VARCHAR(1024) CHARACTER SET ascii COLLATE ascii_bin NULL,
 PRIMARY KEY(case_ref,version_no,action_name), UNIQUE(case_ref,request_id),
 FOREIGN KEY(case_ref,version_no) REFERENCES marketing_hr_case_version(case_ref,version_no),
 CHECK(actor_id>0 AND action_name IN ('RECIPIENT_ACCEPT','INDEPENDENT_REVIEW','INDEPENDENT_REJECT','REVIEW_REVOKE','ACTIVATE'))
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS marketing_hr_case_domain_receipt (
 case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, version_no BIGINT NOT NULL,
 domain_name VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, effect_name VARCHAR(20) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 receipt_id CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 PRIMARY KEY(case_ref,version_no,domain_name,effect_name), UNIQUE(domain_name,effect_name,receipt_id),
 FOREIGN KEY(case_ref,version_no) REFERENCES marketing_hr_case_version(case_ref,version_no),
 CHECK(domain_name IN ('CUSTOMER','LISTING','MARKETING','AGENT') AND effect_name IN ('PREPARED_NO_EFFECT','EFFECTIVE'))
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS marketing_hr_image_batch_origin (
 batch_id CHAR(36) PRIMARY KEY,company_id BIGINT NOT NULL,original_store BIGINT NOT NULL,author_user BIGINT NOT NULL,author_broker BIGINT NOT NULL,
 ingress_digest CHAR(64) NOT NULL,scope_digest CHAR(64) NOT NULL,
 CHECK(company_id>0 AND original_store>0 AND author_user>0 AND author_broker>0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS marketing_hr_image_origin (
 image_uuid CHAR(36) PRIMARY KEY,kind VARCHAR(16) NOT NULL,producer_ref VARCHAR(128) NOT NULL,company_id BIGINT NOT NULL,original_store BIGINT NOT NULL,
 author_user BIGINT NOT NULL,author_broker BIGINT NOT NULL,base_hash CHAR(64) NOT NULL,ingress_digest CHAR(64) NOT NULL,
 scope_digest CHAR(64) NOT NULL,source_digest CHAR(64) NOT NULL,
 CHECK(kind IN ('ORIGINAL','DERIVATIVE') AND company_id>0 AND original_store>0 AND author_user>0 AND author_broker>0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS marketing_hr_trade_draft_handler (
 old_draft_id CHAR(40) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, old_revision BIGINT NOT NULL,
 case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, case_version BIGINT NOT NULL,
 manifest_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, target_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 company_id BIGINT NOT NULL, original_store BIGINT NOT NULL, outgoing_user_id BIGINT NOT NULL,
 receiver_user_id BIGINT NOT NULL, receiver_broker_id BIGINT NOT NULL, domain_receipt CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 PRIMARY KEY(old_draft_id,old_revision), FOREIGN KEY(old_draft_id,old_revision) REFERENCES marketing_hr_trade_draft_store_origin(draft_id,revision_no),
 CHECK(case_version>0 AND company_id>0 AND original_store>0 AND receiver_user_id>0 AND receiver_broker_id>0 AND outgoing_user_id<>receiver_user_id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS marketing_hr_trade_draft_continuation (
 old_draft_id CHAR(40) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, old_revision BIGINT NOT NULL,
 case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, case_version BIGINT NOT NULL,
 successor_draft_id CHAR(40) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, successor_revision BIGINT NOT NULL,
 actor_id BIGINT NOT NULL, request_hash BINARY(32) NOT NULL,
 PRIMARY KEY(old_draft_id,old_revision), UNIQUE(successor_draft_id,successor_revision),
 FOREIGN KEY(old_draft_id,old_revision) REFERENCES marketing_hr_trade_draft_handler(old_draft_id,old_revision),
 FOREIGN KEY(successor_draft_id,successor_revision) REFERENCES marketing_trade_draft_revision(draft_id,revision),
 CHECK(actor_id>0 AND successor_revision=1 AND case_version>0)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS marketing_hr_private_import_origin (
 image_uuid CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
 company_id BIGINT NOT NULL,original_store_id BIGINT NOT NULL,original_author_id BIGINT NOT NULL,original_broker_id BIGINT NOT NULL,
 submitted_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 sanitized_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 ingress_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 signed_scope_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 CONSTRAINT uq_mhpio_ingress UNIQUE (ingress_digest),
 CONSTRAINT fk_mhpio_original FOREIGN KEY (image_uuid) REFERENCES marketing_private_image_import(image_uuid),
 CONSTRAINT ck_mhpio_exact CHECK (company_id>0 AND original_store_id>0 AND original_author_id>0 AND original_broker_id>0),
 KEY ix_mhpio_author(original_author_id,image_uuid)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS marketing_hr_private_import_manager (
 image_uuid CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
 case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,case_version BIGINT NOT NULL,
 target_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, domain_receipt CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 manager_user_id BIGINT NOT NULL,manager_broker_id BIGINT NOT NULL,company_id BIGINT NOT NULL,original_store BIGINT NOT NULL,
 author_user_id BIGINT NOT NULL,private_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 FOREIGN KEY(image_uuid) REFERENCES marketing_hr_private_import_origin(image_uuid),
 CHECK(case_version>0 AND manager_user_id>0 AND manager_broker_id>0 AND company_id>0 AND original_store>0 AND author_user_id>0 AND manager_user_id<>author_user_id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS marketing_hr_private_import_prepare (
 image_uuid CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
 case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, case_version BIGINT NOT NULL,
 target_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 source_version CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 manager_user_id BIGINT NOT NULL, manager_broker_id BIGINT NOT NULL,
 prepared_receipt CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 effect_receipt CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
 FOREIGN KEY(image_uuid) REFERENCES marketing_hr_private_import_origin(image_uuid),
 FOREIGN KEY(case_ref,case_version) REFERENCES marketing_hr_case_version(case_ref,version_no),
 CHECK(case_version>0 AND manager_user_id>0 AND manager_broker_id>0)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS marketing_hr_direct_source_responsibility (
 image_uuid VARCHAR(36) NOT NULL PRIMARY KEY, publication_id VARCHAR(36) NULL,
 case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, case_version BIGINT NOT NULL,
 target_digest CHAR(64) NOT NULL, source_version CHAR(64) NOT NULL, parent_hash CHAR(64) NOT NULL,
 company_id BIGINT NOT NULL, original_store BIGINT NOT NULL, author_user BIGINT NOT NULL,
 manager_user BIGINT NOT NULL, manager_broker BIGINT NOT NULL,
 prepared_receipt CHAR(64) NOT NULL, effect_receipt CHAR(64) NULL,
 source_kind VARCHAR(16) NOT NULL DEFAULT 'DERIVATIVE', source_revision BIGINT NOT NULL DEFAULT 1,
 CHECK(source_revision>0 AND (
       (source_kind IN ('ORIGINAL','DERIVATIVE') AND publication_id IS NOT NULL)
    OR (source_kind IN ('ORIGINAL_DRAFT','DERIVATIVE_DRAFT') AND publication_id IS NULL))),
 FOREIGN KEY(case_ref,case_version) REFERENCES marketing_hr_case_version(case_ref,version_no),
 CHECK(case_version>0 AND company_id>0 AND original_store>0 AND author_user>0
   AND manager_user>0 AND manager_broker>0 AND author_user<>manager_user)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS marketing_hr_direct_source_decision (
 decision_id VARCHAR(36) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL PRIMARY KEY,image_uuid VARCHAR(36) NOT NULL,
 publication_id VARCHAR(36) NOT NULL,effect_receipt CHAR(64) NOT NULL,decided_by BIGINT NOT NULL,
 FOREIGN KEY(image_uuid) REFERENCES marketing_hr_direct_source_responsibility(image_uuid),
 FOREIGN KEY(decision_id) REFERENCES marketing_derivative_decision(decision_id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS marketing_hr_workflow_save_origin (
 task_id VARCHAR(128) NOT NULL,run_id VARCHAR(128) NOT NULL,request_id VARCHAR(128) NOT NULL,
 author_user_id BIGINT NOT NULL,author_broker_id BIGINT NOT NULL,company_id BIGINT NOT NULL,store_org_id BIGINT NOT NULL,
 listing_id BIGINT NOT NULL,initial_request_digest CHAR(64) NOT NULL,initial_authority_digest CHAR(64) NOT NULL,
 continuation_id VARCHAR(128) NULL,continuation_digest CHAR(64) NULL,result_message_id VARCHAR(128) NULL,
 content_id VARCHAR(40) NULL,revision_no BIGINT NULL,content_hash CHAR(64) NULL,finish_authority_digest CHAR(64) NULL,
 PRIMARY KEY(task_id),KEY ix_hr_workflow_save_actor(author_user_id,task_id),UNIQUE KEY uk_hr_workflow_save_content(content_id,revision_no),
 FOREIGN KEY(task_id) REFERENCES marketing_workflow_draft_task(task_id),
 FOREIGN KEY(task_id,continuation_id) REFERENCES marketing_workflow_draft_receipt(task_id,request_message_id),
 FOREIGN KEY(content_id,revision_no) REFERENCES marketing_workflow_draft_revision(content_id,revision_no),
 CHECK(author_user_id>0 AND author_broker_id>0 AND company_id>0 AND store_org_id>0 AND listing_id>0),
 CHECK((continuation_id IS NULL AND continuation_digest IS NULL AND result_message_id IS NULL AND content_id IS NULL
    AND revision_no IS NULL AND content_hash IS NULL AND finish_authority_digest IS NULL) OR
    (continuation_id IS NOT NULL AND continuation_digest IS NOT NULL AND result_message_id IS NOT NULL AND content_id IS NOT NULL
    AND revision_no IS NOT NULL AND revision_no=1 AND content_hash IS NOT NULL AND finish_authority_digest IS NOT NULL))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS marketing_hr_workflow_review_origin(
 review_task_id VARCHAR(128) NOT NULL,step_kind VARCHAR(16) NOT NULL,save_task_id VARCHAR(128) NOT NULL,
 content_id VARCHAR(40) NOT NULL,revision_no BIGINT NOT NULL,content_hash CHAR(64) NOT NULL,
 original_actor BIGINT NOT NULL,company_id BIGINT NOT NULL,original_store BIGINT NOT NULL,original_broker BIGINT NOT NULL,
 request_message_id VARCHAR(128) NOT NULL,receipt_message_id VARCHAR(128) NOT NULL,request_digest CHAR(64) NOT NULL,
 receipt_digest CHAR(64) NOT NULL,authority_digest CHAR(64) NOT NULL,approval_id VARCHAR(128) NULL,
 decision_approval_id VARCHAR(128) NULL,
 original_deadline TIMESTAMP(6) NOT NULL,recorded_at TIMESTAMP(6) NOT NULL,
 PRIMARY KEY(review_task_id,step_kind),UNIQUE(review_task_id,request_message_id),
 FOREIGN KEY(save_task_id) REFERENCES marketing_hr_workflow_save_origin(task_id),
 FOREIGN KEY(content_id,revision_no) REFERENCES marketing_workflow_draft_revision(content_id,revision_no),
 FOREIGN KEY(review_task_id,request_message_id) REFERENCES marketing_workflow_draft_receipt(task_id,request_message_id),
 FOREIGN KEY(approval_id) REFERENCES marketing_workflow_draft_approval(approval_id),
 CHECK(original_actor>0 AND company_id>0 AND original_store>0 AND original_broker>0 AND revision_no=1),
 CHECK(recorded_at<original_deadline AND ((step_kind='OPEN' AND approval_id IS NULL AND decision_approval_id IS NULL)
       OR (step_kind='DECISION' AND approval_id IS NULL AND decision_approval_id IS NOT NULL)
       OR (step_kind='APPROVED' AND approval_id IS NOT NULL AND decision_approval_id IS NULL)))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS marketing_hr_workflow_save_handler (
 content_id VARCHAR(40) NOT NULL,revision_no BIGINT NOT NULL,case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 case_version BIGINT NOT NULL,target_digest CHAR(64) NOT NULL,source_version CHAR(64) NOT NULL,
 author_user_id BIGINT NOT NULL,receiver_user_id BIGINT NOT NULL,receiver_broker_id BIGINT NOT NULL,original_store BIGINT NOT NULL,
 prepared_receipt CHAR(64) NOT NULL,effective_receipt CHAR(64) NULL,
 PRIMARY KEY(content_id,revision_no),UNIQUE KEY uk_hr_workflow_save_case_member(case_ref,case_version,content_id,revision_no),
 FOREIGN KEY(content_id,revision_no) REFERENCES marketing_workflow_draft_revision(content_id,revision_no),
 FOREIGN KEY(case_ref,case_version) REFERENCES marketing_hr_case_version(case_ref,version_no),
 CHECK(revision_no=1 AND case_version>0 AND author_user_id>0 AND receiver_user_id>0 AND receiver_broker_id>0 AND original_store>0 AND author_user_id<>receiver_user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS marketing_hr_mixed_claim(
  case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  version_no BIGINT NOT NULL,
  target_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  source_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  image_uuid CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  content_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  direct_uuid CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
  direct_prepare CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
  direct_effect CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
  image_prepare CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  draft_prepare CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  domain_prepare CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  image_effect CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
  draft_effect CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
  domain_effect CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
  PRIMARY KEY(case_ref,version_no),
  FOREIGN KEY(case_ref,version_no) REFERENCES marketing_hr_case_version(case_ref,version_no),
  CHECK ((direct_uuid IS NULL AND direct_prepare IS NULL AND direct_effect IS NULL)
      OR (direct_uuid IS NOT NULL AND direct_prepare IS NOT NULL
          AND ((domain_effect IS NULL AND direct_effect IS NULL) OR (domain_effect IS NOT NULL AND direct_effect IS NOT NULL)))),
  CHECK ((image_effect IS NULL AND draft_effect IS NULL AND domain_effect IS NULL)
      OR (image_effect IS NOT NULL AND draft_effect IS NOT NULL AND domain_effect IS NOT NULL))
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS marketing_hr_bundle_claim(
 case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 version_no BIGINT NOT NULL,
 target_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 source_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 approved_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 domain_prepare CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 domain_effect CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
 PRIMARY KEY(case_ref,version_no),
 UNIQUE(domain_prepare), UNIQUE(domain_effect),
 FOREIGN KEY(case_ref,version_no) REFERENCES marketing_hr_case_version(case_ref,version_no)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS marketing_hr_bundle_member(
 case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 version_no BIGINT NOT NULL,
 member_kind VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 member_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 member_version CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 member_prepare CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 member_effect CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
 PRIMARY KEY(case_ref,version_no,member_kind,member_id),
 UNIQUE(member_prepare), UNIQUE(member_effect),
 CHECK(member_kind IN ('PRIVATE_PNG','DIRECT_SOURCE','STORE_DRAFT','TRADE_DRAFT')),
 FOREIGN KEY(case_ref,version_no) REFERENCES marketing_hr_bundle_claim(case_ref,version_no)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS marketing_hr_private_scope_fence(
   actor_id BIGINT NOT NULL PRIMARY KEY,
   case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
   version_no BIGINT NULL,
   target_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
   FOREIGN KEY(case_ref,version_no) REFERENCES marketing_hr_case_version(case_ref,version_no),
   CHECK ((case_ref IS NULL AND version_no IS NULL AND target_digest IS NULL) OR
          (case_ref IS NOT NULL AND version_no>0 AND target_digest IS NOT NULL))
 ) ENGINE=InnoDB;
