-- 初始源观测不等于共同联系方式。仅新真实确认记录，不回填、不覆盖任何原档。
CREATE TABLE IF NOT EXISTS customer_person_shared_contact (
 person_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
 mobile VARCHAR(32) NULL,wechat_no VARCHAR(64) NULL,
 confirmed_version BIGINT NOT NULL,confirmed_by_user_id BIGINT NOT NULL,confirmed_ms BIGINT NOT NULL,
 CONSTRAINT fk_shared_owner_contact_person FOREIGN KEY(person_id) REFERENCES customer_person(person_id),
 CONSTRAINT ck_shared_owner_contact_present CHECK(mobile IS NOT NULL OR wechat_no IS NOT NULL)
) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS customer_person_shared_contact_change (
 actor_user_id BIGINT NOT NULL,request_id VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 command_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 person_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,source_profile_id BIGINT NOT NULL,
 listing_id BIGINT NOT NULL,listing_version BIGINT NOT NULL,company_id BIGINT NOT NULL,
 binding_ref CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,permission_revision BIGINT NOT NULL,
 prior_version BIGINT NOT NULL,resulting_version BIGINT NOT NULL,prior_confirmed BOOLEAN NOT NULL,
 prior_mobile VARCHAR(32) NULL,prior_wechat_no VARCHAR(64) NULL,new_mobile VARCHAR(32) NULL,new_wechat_no VARCHAR(64) NULL,
 recorded_ms BIGINT NOT NULL,PRIMARY KEY(actor_user_id,request_id),
 UNIQUE KEY uk_shared_contact_person_version(person_id,resulting_version),
 CONSTRAINT fk_shared_contact_change_person FOREIGN KEY(person_id) REFERENCES customer_person(person_id),
 CONSTRAINT fk_shared_contact_change_source FOREIGN KEY(source_profile_id) REFERENCES customer_profile(id),
 CONSTRAINT ck_shared_contact_change_version CHECK(resulting_version=prior_version+1 AND prior_version>0 AND listing_id>0 AND listing_version>=0 AND company_id>0)
) ENGINE=InnoDB;
