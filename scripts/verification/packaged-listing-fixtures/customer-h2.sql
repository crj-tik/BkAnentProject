-- 只准备一个虚构业主，档案查询与校验走 Customer 实际服务。
CREATE TABLE IF NOT EXISTS customer_profile (
    id BIGINT NOT NULL AUTO_INCREMENT,
    profile_type VARCHAR(32) NOT NULL,
    name VARCHAR(64) NOT NULL,
    mobile VARCHAR(32) NOT NULL,
    wechat_no VARCHAR(64) NULL,
    gender VARCHAR(16) NULL,
    intention VARCHAR(64) NULL,
    preferred_area VARCHAR(128) NULL,
    preferred_layout VARCHAR(64) NULL,
    budget_min DECIMAL(12, 2) NULL,
    budget_max DECIMAL(12, 2) NULL,
    preferred_area_min DECIMAL(10, 2) NULL,
    preferred_area_max DECIMAL(10, 2) NULL,
    broker_id BIGINT NULL,
    source_channel VARCHAR(64) NULL,
    remark VARCHAR(255) NULL,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    deleted TINYINT NOT NULL DEFAULT 0,
    PRIMARY KEY (id),
    KEY idx_customer_profile_profile_type (profile_type),
    KEY idx_customer_profile_mobile (mobile),
    KEY idx_customer_profile_broker_id (broker_id)
);
ALTER TABLE customer_profile ADD COLUMN owner_user_id BIGINT;
INSERT INTO customer_profile(id,profile_type,name,mobile,broker_id,owner_user_id,deleted)
VALUES (70001,'OWNER','隔离合成业主','00000000000',401,103,0);
