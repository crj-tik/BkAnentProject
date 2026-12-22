CREATE TABLE IF NOT EXISTS marketing_hr_trade_draft_store_origin (
 draft_id CHAR(40) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, revision_no BIGINT NOT NULL,
 author_user_id BIGINT NOT NULL,author_broker_id BIGINT NOT NULL,company_id BIGINT NOT NULL,store_id BIGINT NOT NULL,
 content_digest BINARY(32) NOT NULL, body_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 auth_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 PRIMARY KEY(draft_id,revision_no), FOREIGN KEY(draft_id,revision_no) REFERENCES marketing_trade_draft_revision(draft_id,revision),
 CHECK(revision_no>0 AND author_user_id>0 AND author_broker_id>0 AND company_id>0 AND store_id>0)
) ENGINE=InnoDB;
CREATE TABLE marketing_hr_trade_draft_handler (
 old_draft_id CHAR(40) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, old_revision BIGINT NOT NULL,
 case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, case_version BIGINT NOT NULL,
 manifest_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, target_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 company_id BIGINT NOT NULL, original_store BIGINT NOT NULL, outgoing_user_id BIGINT NOT NULL,
 receiver_user_id BIGINT NOT NULL, receiver_broker_id BIGINT NOT NULL, domain_receipt CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 PRIMARY KEY(old_draft_id,old_revision), FOREIGN KEY(old_draft_id,old_revision) REFERENCES marketing_hr_trade_draft_store_origin(draft_id,revision_no),
 CHECK(case_version>0 AND company_id>0 AND original_store>0 AND receiver_user_id>0 AND receiver_broker_id>0 AND outgoing_user_id<>receiver_user_id)
) ENGINE=InnoDB;
CREATE TABLE marketing_hr_trade_draft_continuation (
 old_draft_id CHAR(40) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, old_revision BIGINT NOT NULL,
 case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, case_version BIGINT NOT NULL,
 successor_draft_id CHAR(40) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, successor_revision BIGINT NOT NULL,
 actor_id BIGINT NOT NULL, request_hash BINARY(32) NOT NULL,
 PRIMARY KEY(old_draft_id,old_revision), UNIQUE(successor_draft_id,successor_revision),
 FOREIGN KEY(old_draft_id,old_revision) REFERENCES marketing_hr_trade_draft_handler(old_draft_id,old_revision),
 FOREIGN KEY(successor_draft_id,successor_revision) REFERENCES marketing_trade_draft_revision(draft_id,revision),
 CHECK(actor_id>0 AND successor_revision=1 AND case_version>0)
) ENGINE=InnoDB;
