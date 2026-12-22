CREATE TABLE listing_hr_transfer_handler (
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
CREATE TABLE listing_hr_transfer_continuation (
 submission_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
 signing_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,version_no BIGINT NOT NULL,
 effect_id CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,actual_actor BIGINT NOT NULL,actual_broker BIGINT NOT NULL,
 FOREIGN KEY(submission_id) REFERENCES listing_transfer_submission(submission_id), FOREIGN KEY(signing_id) REFERENCES listing_hr_transfer_handler(signing_id),
 CHECK(version_no>0 AND actual_actor>0 AND actual_broker>0)
) ENGINE=InnoDB;
