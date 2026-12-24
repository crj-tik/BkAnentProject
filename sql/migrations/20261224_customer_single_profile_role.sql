-- 当前单角色兼容写：角色是真源，主档案仍供已存在的原店交接和受证UCID回填使用。
CREATE TABLE IF NOT EXISTS customer_profile_role (
    profile_id BIGINT NOT NULL,
    role_code VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    owner_user_id BIGINT NULL,
    broker_id BIGINT NULL,
    role_version BIGINT NOT NULL DEFAULT 1,
    source_kind VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    created_by_user_id BIGINT NULL,
    PRIMARY KEY (profile_id,role_code),
    CONSTRAINT fk_customer_profile_role_profile FOREIGN KEY (profile_id) REFERENCES customer_profile(id),
    CONSTRAINT ck_customer_role_code CHECK (role_code IN ('CUSTOMER','OWNER')),
    CONSTRAINT ck_customer_role_version CHECK (role_version >= 1)
) ENGINE=InnoDB;

DELIMITER $$
CREATE TRIGGER IF NOT EXISTS customer_profile_role_insert
AFTER INSERT ON customer_profile FOR EACH ROW
BEGIN
    IF CAST(UPPER(NEW.profile_type) AS BINARY) IN (BINARY 'CUSTOMER',BINARY 'OWNER') THEN
        INSERT INTO customer_profile_role
            (profile_id,role_code,owner_user_id,broker_id,role_version,source_kind)
        VALUES (NEW.id,UPPER(NEW.profile_type),NEW.owner_user_id,NEW.broker_id,1,'PROFILE_INSERT');
    END IF;
END$$

CREATE TRIGGER IF NOT EXISTS customer_profile_role_owner_compat
AFTER UPDATE ON customer_profile FOR EACH ROW
BEGIN
    -- 既有受管交接及证据回填和当前主记录同事务；不为未来多角色自动选择角色。
    IF NOT (NEW.owner_user_id <=> OLD.owner_user_id) OR NOT (NEW.broker_id <=> OLD.broker_id) THEN
        IF CAST(UPPER(OLD.profile_type) AS BINARY) NOT IN (BINARY 'CUSTOMER',BINARY 'OWNER')
            OR NOT (CAST(UPPER(NEW.profile_type) AS BINARY) <=> CAST(UPPER(OLD.profile_type) AS BINARY))
            OR (SELECT COUNT(*) FROM customer_profile_role WHERE profile_id=OLD.id) <> 1 THEN
            SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='CUSTOMER_ROLE_ASSIGNMENT_CONFLICT';
        END IF;
        UPDATE customer_profile_role SET owner_user_id=NEW.owner_user_id,broker_id=NEW.broker_id,
            role_version=role_version+1
        WHERE profile_id=OLD.id AND role_code=UPPER(OLD.profile_type)
            AND owner_user_id <=> OLD.owner_user_id AND broker_id <=> OLD.broker_id;
        IF ROW_COUNT() <> 1 THEN
            SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='CUSTOMER_ROLE_ASSIGNMENT_CONFLICT';
        END IF;
    END IF;
END$$
DELIMITER ;

-- 只迁移可核实的旧角色及原负责人字段；旧创建人或空身份不推断，不覆盖已有角色。
INSERT INTO customer_profile_role
    (profile_id,role_code,owner_user_id,broker_id,role_version,source_kind)
SELECT p.id,UPPER(p.profile_type),p.owner_user_id,p.broker_id,1,'LEGACY_OBSERVED'
FROM customer_profile p
WHERE CAST(UPPER(p.profile_type) AS BINARY) IN (BINARY 'CUSTOMER',BINARY 'OWNER')
AND NOT EXISTS (SELECT 1 FROM customer_profile_role r WHERE r.profile_id=p.id);
