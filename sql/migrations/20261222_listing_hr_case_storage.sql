-- 4.7 的版本化受管存储。只创建空表，不安装触发器、过程、授权或历史补录，不启用业务能力。
CREATE TABLE IF NOT EXISTS listing_hr_scope_actor_lock(actor_id BIGINT NOT NULL PRIMARY KEY) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS listing_hr_scope_admission (
 kind VARCHAR(32) NOT NULL,entry_id VARCHAR(40) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 actor_id BIGINT NOT NULL,company_id BIGINT NOT NULL,original_store BIGINT NOT NULL,authority_digest CHAR(64) NOT NULL,
 PRIMARY KEY(kind,entry_id),KEY ix_listing_hr_scope_actor(actor_id,company_id,original_store),
 CHECK(actor_id>0 AND company_id>0 AND original_store>0)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS listing_hr_scope_reservation (
 actor_id BIGINT NOT NULL,company_id BIGINT NOT NULL,original_store BIGINT NOT NULL,case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 version_no BIGINT NOT NULL,target_digest CHAR(64) NOT NULL,prepare_digest CHAR(64) NOT NULL,
 PRIMARY KEY(actor_id,company_id,original_store),UNIQUE(case_ref,version_no),
 FOREIGN KEY(actor_id) REFERENCES listing_hr_scope_actor_lock(actor_id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS listing_hr_vacant_receipt (
 case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,version_no BIGINT NOT NULL,
 binding_digest CHAR(64) NOT NULL,source_digest CHAR(64) NOT NULL,approved_digest CHAR(64) NOT NULL,
 recipient_broker BIGINT NOT NULL,prepare_digest CHAR(64) NOT NULL,effect_digest CHAR(64) NULL,
 prepared_ms BIGINT NOT NULL DEFAULT 0,
 PRIMARY KEY(case_ref,version_no),UNIQUE(prepare_digest),UNIQUE(effect_digest)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS listing_hr_application_origin (
 application_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 listing_id BIGINT NOT NULL,submitted_version BIGINT NOT NULL,company_id BIGINT NOT NULL,original_store BIGINT NOT NULL,
 actor_user_id BIGINT NOT NULL,broker_id BIGINT NOT NULL,command_digest CHAR(64) NOT NULL,ingress_digest CHAR(64) NOT NULL,
 authority_digest CHAR(64) NOT NULL,listing_origin CHAR(64) NOT NULL,facts_digest CHAR(64) NOT NULL,PRIMARY KEY(application_id),
 FOREIGN KEY(application_id) REFERENCES listing_application(application_id),
 CHECK(listing_id>0 AND company_id>0 AND original_store>0 AND actor_user_id>0 AND broker_id>0)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS listing_hr_appointment_handler (
 appointment_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY, listing_id BIGINT NOT NULL,
 case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, version_no BIGINT NOT NULL,
 target_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, source_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 original_actor BIGINT NOT NULL, original_broker BIGINT NOT NULL, next_actor BIGINT NOT NULL,next_broker BIGINT NOT NULL, original_store BIGINT NOT NULL,
 prepared_id CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,effect_id CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
 FOREIGN KEY(appointment_id) REFERENCES listing_viewing_appointment(appointment_id),
 CHECK(listing_id>0 AND version_no>0 AND original_actor>0 AND original_broker>0 AND next_actor>0 AND next_broker>0 AND original_store>0)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS listing_hr_collaboration_buyer_handler (
 collaboration_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,listing_id BIGINT NOT NULL,case_ref CHAR(36) NOT NULL,
 version_no BIGINT NOT NULL,target_digest CHAR(64) NOT NULL,source_digest CHAR(64) NOT NULL,company_id BIGINT NOT NULL,
 original_store BIGINT NOT NULL,original_actor BIGINT NOT NULL,original_broker BIGINT NOT NULL,next_actor BIGINT NOT NULL,next_broker BIGINT NOT NULL,
 deadline_ms BIGINT NOT NULL,prepared_id CHAR(64) NOT NULL,effect_id CHAR(64) NULL,original_request_digest CHAR(64) NOT NULL,manifest_digest CHAR(64) NOT NULL,
 PRIMARY KEY(collaboration_id),FOREIGN KEY(collaboration_id) REFERENCES listing_signing_collaboration(collaboration_id),
 CHECK(original_actor<>next_actor AND original_broker<>next_broker AND deadline_ms>0)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS listing_hr_collaboration_buyer_decision (
 collaboration_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,case_ref CHAR(36) NOT NULL,version_no BIGINT NOT NULL,effect_id CHAR(64) NOT NULL,
 actual_actor BIGINT NOT NULL,actual_broker BIGINT NOT NULL,profile_id BIGINT NOT NULL,attestation_id CHAR(36) NOT NULL,identity_revision BIGINT NOT NULL,
 request_id VARCHAR(96) NOT NULL,confirmed_ms BIGINT NOT NULL,scope_digest CHAR(64) NOT NULL,
 PRIMARY KEY(collaboration_id),UNIQUE(actual_actor,request_id),FOREIGN KEY(collaboration_id) REFERENCES listing_hr_collaboration_buyer_handler(collaboration_id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS listing_hr_collaboration_registration_buyer (
 signing_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 collaboration_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 listing_id BIGINT NOT NULL, actual_buyer BIGINT NOT NULL, actual_broker BIGINT NOT NULL,
 case_ref CHAR(36) NOT NULL, version_no BIGINT NOT NULL, effect_id CHAR(64) NOT NULL, confirmation_digest CHAR(64) NOT NULL,
 PRIMARY KEY(signing_id),UNIQUE(collaboration_id),
 FOREIGN KEY(signing_id) REFERENCES listing_signing_registration(signing_id),
 FOREIGN KEY(collaboration_id) REFERENCES listing_hr_collaboration_buyer_decision(collaboration_id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS listing_hr_collaboration_side (
 collaboration_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 collaboration_version BIGINT NOT NULL,side_name VARCHAR(8) NOT NULL,actor_user_id BIGINT NOT NULL,broker_id BIGINT NOT NULL,
 company_id BIGINT NOT NULL,original_store BIGINT NOT NULL,confirmed_ms BIGINT NOT NULL,party_digest CHAR(64) NOT NULL,
 command_key VARCHAR(96) NOT NULL,ingress_digest CHAR(64) NOT NULL,authority_digest CHAR(64) NOT NULL,pair_digest CHAR(64) NOT NULL,
 PRIMARY KEY(collaboration_id,side_name),FOREIGN KEY(collaboration_id) REFERENCES listing_signing_collaboration(collaboration_id),
 CHECK(side_name IN ('buyer','seller') AND collaboration_version=1 AND original_store>0 AND actor_user_id>0 AND broker_id>0 AND company_id>0)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS listing_hr_completed_trade_receipt (
 local_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 listing_id BIGINT NOT NULL,case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,version_no BIGINT NOT NULL,
 target_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,source_ref CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 source_version CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,prepared_id CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 effect_id CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
 PRIMARY KEY(local_ref),UNIQUE(case_ref,version_no,listing_id),UNIQUE(prepared_id),UNIQUE(effect_id),
 FOREIGN KEY(listing_id) REFERENCES listing_info(id), CHECK(version_no>0)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS listing_hr_domain_effect (
 case_ref CHAR(36) NOT NULL,version_no BIGINT NOT NULL,target_digest CHAR(64) NOT NULL,domain_effect CHAR(64) NOT NULL,
 PRIMARY KEY(case_ref,version_no), UNIQUE(domain_effect)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS listing_hr_domain_effect_item (
 domain_effect CHAR(64) NOT NULL,member_key VARCHAR(180) NOT NULL,PRIMARY KEY(domain_effect,member_key),
 FOREIGN KEY(domain_effect) REFERENCES listing_hr_domain_effect(domain_effect)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS listing_hr_domain_prepare (
 case_ref CHAR(36) NOT NULL,version_no BIGINT NOT NULL,target_digest CHAR(64) NOT NULL,domain_prepared CHAR(64) NOT NULL,
 PRIMARY KEY(case_ref,version_no),UNIQUE(domain_prepared)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS listing_hr_domain_prepare_item (
 domain_prepared CHAR(64) NOT NULL,member_key VARCHAR(180) NOT NULL,PRIMARY KEY(domain_prepared,member_key),
 FOREIGN KEY(domain_prepared) REFERENCES listing_hr_domain_prepare(domain_prepared)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS listing_hr_signing_followup (
 signing_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,listing_id BIGINT NOT NULL,
 case_ref CHAR(36) NOT NULL,version_no BIGINT NOT NULL,target_digest CHAR(64) NOT NULL,source_digest CHAR(64) NOT NULL,
 company_id BIGINT NOT NULL,original_store BIGINT NOT NULL,original_actor BIGINT NOT NULL,next_actor BIGINT NOT NULL,next_broker BIGINT NOT NULL,
 prepared_id CHAR(64) NOT NULL,effect_id CHAR(64) NULL,
 FOREIGN KEY(signing_id) REFERENCES listing_signing_registration(signing_id),
 CHECK(listing_id>0 AND version_no>0 AND company_id>0 AND original_store>0 AND original_actor>0 AND next_actor>0 AND next_broker>0 AND original_actor<>next_actor)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS listing_hr_registered_property_handler (
 property_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,listing_id BIGINT NOT NULL,
 case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,version_no BIGINT NOT NULL,
 target_digest CHAR(64) NOT NULL,source_version CHAR(64) NOT NULL,original_actor BIGINT NOT NULL,
 original_store BIGINT NOT NULL,next_actor BIGINT NOT NULL,next_broker BIGINT NOT NULL,prepared_id CHAR(64) NOT NULL,
 effect_id CHAR(64) NULL,PRIMARY KEY(property_ref),UNIQUE KEY uk_hr_registered_house(listing_id),KEY ix_hr_registered_next(next_actor),
 FOREIGN KEY(listing_id) REFERENCES listing_info(id),
 CHECK(version_no>0 AND original_store>0 AND original_actor>0 AND next_actor>0 AND next_broker>0 AND original_actor<>next_actor)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS listing_hr_returned_signing_handler (
 signing_id CHAR(36) NOT NULL PRIMARY KEY,listing_id BIGINT NOT NULL,case_ref CHAR(36) NOT NULL,version_no BIGINT NOT NULL,
 target_digest CHAR(64) NOT NULL,company_id BIGINT NOT NULL,original_store BIGINT NOT NULL,original_actor BIGINT NOT NULL,original_broker BIGINT NOT NULL,
 next_actor BIGINT NOT NULL,next_broker BIGINT NOT NULL,source_digest CHAR(64) NOT NULL,prepared_id CHAR(64) NOT NULL,effect_id CHAR(64)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS listing_hr_returned_signing_continuation (
 event_id CHAR(36) NOT NULL PRIMARY KEY,signing_id CHAR(36) NOT NULL,case_ref CHAR(36) NOT NULL,version_no BIGINT NOT NULL,
 effect_id CHAR(64) NOT NULL,actual_actor BIGINT NOT NULL,actual_broker BIGINT NOT NULL
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS listing_hr_transfer_handler (
 signing_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY, listing_id BIGINT NOT NULL,
 case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, version_no BIGINT NOT NULL,
 target_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, effect_id CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
 source_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, prepared_id CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 company_id BIGINT NOT NULL, original_store_id BIGINT NOT NULL, original_actor BIGINT NOT NULL,original_broker BIGINT NOT NULL,
 next_actor BIGINT NOT NULL,next_broker BIGINT NOT NULL,approval_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 hold_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,registration_revision BIGINT NOT NULL,
 return_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, prior_submission_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 prior_evidence_revision BIGINT NOT NULL, prior_material_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 FOREIGN KEY(signing_id) REFERENCES listing_signing_registration(signing_id),
 FOREIGN KEY(prior_submission_id) REFERENCES listing_transfer_submission(submission_id),
 FOREIGN KEY(return_id) REFERENCES listing_transfer_return(return_id),
 CHECK(listing_id>0 AND version_no>0 AND company_id>0 AND original_store_id>0 AND original_actor>0 AND original_broker>0
   AND next_actor>0 AND next_broker>0 AND original_actor<>next_actor AND registration_revision>0 AND prior_evidence_revision>0)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS listing_hr_transfer_continuation (
 submission_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
 signing_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,version_no BIGINT NOT NULL,
 effect_id CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,actual_actor BIGINT NOT NULL,actual_broker BIGINT NOT NULL,
 FOREIGN KEY(submission_id) REFERENCES listing_transfer_submission(submission_id), FOREIGN KEY(signing_id) REFERENCES listing_hr_transfer_handler(signing_id),
 CHECK(version_no>0 AND actual_actor>0 AND actual_broker>0)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS listing_hr_temporary_appointment_origin (
 appointment_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY, listing_id BIGINT NOT NULL,
 listing_version BIGINT NOT NULL,company_id BIGINT NOT NULL,original_store BIGINT NOT NULL,actor_user_id BIGINT NOT NULL,broker_id BIGINT NOT NULL,
 customer_request VARCHAR(128) NOT NULL,customer_digest CHAR(64) NOT NULL,authorization_digest CHAR(64) NOT NULL,
 ingress_digest CHAR(64) NOT NULL,listing_origin CHAR(64) NOT NULL,
 FOREIGN KEY(appointment_id) REFERENCES listing_temporary_viewing_appointment(appointment_id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS listing_hr_temporary_appointment_handler (
 appointment_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY, listing_id BIGINT NOT NULL,
 case_ref CHAR(36) NOT NULL, version_no BIGINT NOT NULL,target_digest CHAR(64) NOT NULL,source_digest CHAR(64) NOT NULL,
 original_actor BIGINT NOT NULL,original_broker BIGINT NOT NULL,next_actor BIGINT NOT NULL,next_broker BIGINT NOT NULL,original_store BIGINT NOT NULL,
 prepared_id CHAR(64) NOT NULL,effect_id CHAR(64) NULL, FOREIGN KEY(appointment_id) REFERENCES listing_temporary_viewing_appointment(appointment_id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS listing_hr_unsigned_signing_handler (
 draft_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,listing_id BIGINT NOT NULL,
 case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,version_no BIGINT NOT NULL,
 target_digest CHAR(64) NOT NULL,company_id BIGINT NOT NULL,original_store BIGINT NOT NULL,original_actor BIGINT NOT NULL,
 original_broker BIGINT NOT NULL,next_actor BIGINT NOT NULL,next_broker BIGINT NOT NULL,source_digest CHAR(64) NOT NULL,
 prepared_id CHAR(64) NOT NULL,effect_id CHAR(64)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS listing_hr_unsigned_signing_submission (
 signing_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
 draft_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL UNIQUE,listing_id BIGINT NOT NULL,
 initial_hold_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 version_no BIGINT NOT NULL,effect_id CHAR(64) NOT NULL,original_actor BIGINT NOT NULL,original_broker BIGINT NOT NULL,
 actual_actor BIGINT NOT NULL,actual_broker BIGINT NOT NULL,company_id BIGINT NOT NULL,original_store BIGINT NOT NULL,receipt_digest CHAR(64) NOT NULL
) ENGINE=InnoDB;
