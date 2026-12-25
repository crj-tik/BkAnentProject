-- 只新增独立项目当前经办与真实转交回执；不回填、重写首位或原档/咨询。
USE bk_customer;
CREATE TABLE IF NOT EXISTS customer_buyer_project_current (
    first_inquiry_id BIGINT NOT NULL PRIMARY KEY,
    current_actor BIGINT NOT NULL, current_broker BIGINT NOT NULL,
    relation_version BIGINT NOT NULL, updated_ms BIGINT NOT NULL,
    CONSTRAINT fk_buyer_project_current_first FOREIGN KEY(first_inquiry_id)
        REFERENCES customer_buyer_project_relationship(first_inquiry_id),
    CONSTRAINT ck_buyer_project_current_target CHECK(current_actor>0 AND current_broker>0 AND relation_version>=2 AND updated_ms>0),
    KEY idx_buyer_project_current_actor(current_actor,first_inquiry_id)
) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS customer_buyer_project_transfer (
    operator_user_id BIGINT NOT NULL, request_id VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    first_inquiry_id BIGINT NOT NULL, command_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    binding_ref CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    prior_version BIGINT NOT NULL, resulting_version BIGINT NOT NULL,
    prior_actor BIGINT NOT NULL, prior_broker BIGINT NOT NULL, next_actor BIGINT NOT NULL, next_broker BIGINT NOT NULL,
    company_id BIGINT NOT NULL, original_store BIGINT NOT NULL,
    operator_permission_revision BIGINT NOT NULL, target_permission_revision BIGINT NOT NULL,
    recorded_ms BIGINT NOT NULL,
    PRIMARY KEY(operator_user_id,request_id),
    UNIQUE KEY uk_buyer_project_transfer_version(first_inquiry_id,resulting_version),
    CONSTRAINT fk_buyer_project_transfer_first FOREIGN KEY(first_inquiry_id)
        REFERENCES customer_buyer_project_relationship(first_inquiry_id),
    CONSTRAINT ck_buyer_project_transfer_versions CHECK(prior_version>=1 AND resulting_version=prior_version+1),
    CONSTRAINT ck_buyer_project_transfer_parties CHECK(prior_actor>0 AND next_actor>0 AND prior_actor<>next_actor
        AND prior_broker>0 AND next_broker>0 AND company_id>0 AND original_store>0
        AND operator_permission_revision>0 AND target_permission_revision>0 AND recorded_ms>0)
) ENGINE=InnoDB;

-- 同一现有 HR 案的真实项目责任项，保留旧项、旧案、主键及索引。
ALTER TABLE customer_hr_case_fence DROP CHECK customer_hr_case_fence_chk_1,
    ADD CONSTRAINT ck_chr_case_project_kind CHECK(resource_kind IN ('PROFILE','INQUIRY','PROJECT')
        AND resource_id>0 AND original_owner>0 AND original_broker>0 AND next_owner>0 AND next_broker>0);
ALTER TABLE customer_hr_case_reservation DROP CHECK customer_hr_case_reservation_chk_1,
    ADD CONSTRAINT ck_chr_reservation_project_kind CHECK(resource_kind IN ('PROFILE','INQUIRY','PROJECT') AND resource_id>0);
