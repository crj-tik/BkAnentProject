-- 个人身份与源业务档分离：绝不由姓名或联系电话合并，也不重写旧原件。
CREATE TABLE IF NOT EXISTS customer_person (
    person_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
    anchor_profile_id BIGINT NOT NULL UNIQUE,
    name VARCHAR(64) NOT NULL,
    mobile VARCHAR(32) NOT NULL,
    wechat_no VARCHAR(64) NULL,
    gender VARCHAR(16) NULL,
    person_version BIGINT NOT NULL DEFAULT 1,
    observed_ms BIGINT NOT NULL,
    CONSTRAINT fk_customer_person_anchor FOREIGN KEY(anchor_profile_id) REFERENCES customer_profile(id)
) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS customer_person_source (
    profile_id BIGINT NOT NULL PRIMARY KEY,
    provisional_person_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL UNIQUE,
    person_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    role_code VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    archived_by_user_id BIGINT NULL,
    archived_ms BIGINT NULL,
    archive_attestation_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
    KEY idx_customer_person_source_person (person_id,profile_id),
    CONSTRAINT fk_customer_person_source_profile FOREIGN KEY(profile_id) REFERENCES customer_profile(id),
    CONSTRAINT fk_customer_person_source_initial FOREIGN KEY(provisional_person_id) REFERENCES customer_person(person_id),
    CONSTRAINT fk_customer_person_source_current FOREIGN KEY(person_id) REFERENCES customer_person(person_id),
    CONSTRAINT ck_customer_person_source_role CHECK(role_code IN ('CUSTOMER','OWNER')),
    CONSTRAINT ck_customer_person_source_archive CHECK(
        (person_id=provisional_person_id AND archived_by_user_id IS NULL AND archived_ms IS NULL AND archive_attestation_id IS NULL)
        OR (person_id<>provisional_person_id AND archived_by_user_id IS NOT NULL AND archived_ms IS NOT NULL AND archive_attestation_id IS NOT NULL))
) ENGINE=InnoDB;
-- 身份唯一性仍只由原 customer_identity_attestation 的全局证件唯一键负责。
-- 这里只保存指向已实际验证旧证据的关系，不造第二份身份证查重证据。
CREATE TABLE IF NOT EXISTS customer_person_identity (
    person_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
    canonical_profile_id BIGINT NOT NULL UNIQUE,
    current_attestation_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    CONSTRAINT fk_customer_person_identity_person FOREIGN KEY(person_id) REFERENCES customer_person(person_id),
    CONSTRAINT fk_customer_person_identity_source FOREIGN KEY(canonical_profile_id) REFERENCES customer_identity_attestation(profile_id)
) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS customer_person_registration_receipt (
    actor_user_id BIGINT NOT NULL,
    request_id VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    request_hash BINARY(32) NOT NULL,
    role_code VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    mode_code VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    broker_id BIGINT NOT NULL,
    receipt_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL UNIQUE,
    result_state VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NULL,
    source_profile_id BIGINT NULL,
    temporary_buyer_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
    recorded_ms BIGINT NULL,
    PRIMARY KEY(actor_user_id,request_id)
) ENGINE=InnoDB;
-- 只为已知源角色初始化独立暂定关系，旧证明未真实验签以前不宣称为人员认证。
INSERT INTO customer_person(person_id,anchor_profile_id,name,mobile,wechat_no,gender,observed_ms)
SELECT UUID(),p.id,p.name,p.mobile,p.wechat_no,p.gender,CAST(UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))*1000 AS UNSIGNED)
FROM customer_profile p JOIN customer_profile_role r ON r.profile_id=p.id AND r.role_code=UPPER(p.profile_type)
WHERE r.role_code IN ('CUSTOMER','OWNER')
AND (SELECT COUNT(*) FROM customer_profile_role rr WHERE rr.profile_id=p.id)=1
AND r.owner_user_id <=> p.owner_user_id AND r.broker_id <=> p.broker_id
AND NOT EXISTS(SELECT 1 FROM customer_person x WHERE x.anchor_profile_id=p.id);
INSERT INTO customer_person_source(profile_id,provisional_person_id,person_id,role_code)
SELECT p.id,x.person_id,x.person_id,r.role_code
FROM customer_profile p JOIN customer_person x ON x.anchor_profile_id=p.id
JOIN customer_profile_role r ON r.profile_id=p.id AND r.role_code=UPPER(p.profile_type)
WHERE (SELECT COUNT(*) FROM customer_profile_role rr WHERE rr.profile_id=p.id)=1
AND r.owner_user_id <=> p.owner_user_id AND r.broker_id <=> p.broker_id
AND NOT EXISTS(SELECT 1 FROM customer_person_source s WHERE s.profile_id=p.id);
