-- 仅隔离受管本案一个买方现经办；不改双经纪历史、卖方、主位或原截止。
CREATE TABLE listing_hr_collaboration_buyer_handler (
 collaboration_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,listing_id BIGINT NOT NULL,case_ref CHAR(36) NOT NULL,
 version_no BIGINT NOT NULL,target_digest CHAR(64) NOT NULL,source_digest CHAR(64) NOT NULL,company_id BIGINT NOT NULL,
 original_store BIGINT NOT NULL,original_actor BIGINT NOT NULL,original_broker BIGINT NOT NULL,next_actor BIGINT NOT NULL,next_broker BIGINT NOT NULL,
 deadline_ms BIGINT NOT NULL,prepared_id CHAR(64) NOT NULL,effect_id CHAR(64) NULL,original_request_digest CHAR(64) NOT NULL,manifest_digest CHAR(64) NOT NULL,
 PRIMARY KEY(collaboration_id),FOREIGN KEY(collaboration_id) REFERENCES listing_signing_collaboration(collaboration_id),
 CHECK(original_actor<>next_actor AND original_broker<>next_broker AND deadline_ms>0)
) ENGINE=InnoDB;
CREATE TABLE listing_hr_collaboration_buyer_decision (
 collaboration_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,case_ref CHAR(36) NOT NULL,version_no BIGINT NOT NULL,effect_id CHAR(64) NOT NULL,
 actual_actor BIGINT NOT NULL,actual_broker BIGINT NOT NULL,profile_id BIGINT NOT NULL,attestation_id CHAR(36) NOT NULL,identity_revision BIGINT NOT NULL,
 request_id VARCHAR(96) NOT NULL,confirmed_ms BIGINT NOT NULL,scope_digest CHAR(64) NOT NULL,
 PRIMARY KEY(collaboration_id),UNIQUE(actual_actor,request_id),FOREIGN KEY(collaboration_id) REFERENCES listing_hr_collaboration_buyer_handler(collaboration_id)
) ENGINE=InnoDB;

-- 合作两方原件不改，实际新买方与新主位的耐久关联写在登记同事务。
CREATE TABLE listing_hr_collaboration_registration_buyer (
 signing_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 collaboration_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 listing_id BIGINT NOT NULL, actual_buyer BIGINT NOT NULL, actual_broker BIGINT NOT NULL,
 case_ref CHAR(36) NOT NULL, version_no BIGINT NOT NULL, effect_id CHAR(64) NOT NULL, confirmation_digest CHAR(64) NOT NULL,
 PRIMARY KEY(signing_id),UNIQUE(collaboration_id),
 FOREIGN KEY(signing_id) REFERENCES listing_signing_registration(signing_id),
 FOREIGN KEY(collaboration_id) REFERENCES listing_hr_collaboration_buyer_decision(collaboration_id)
) ENGINE=InnoDB;
