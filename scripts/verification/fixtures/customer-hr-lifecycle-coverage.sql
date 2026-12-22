-- 仅独立原生回环 Customer 测试库，不能加到默认库初始化。
-- 无客户姓名、正文、账号或秘钥；在业务写事务中捕获覆盖及终态版本。
CREATE TABLE customer_hr_lifecycle_event (
 event_id BIGINT AUTO_INCREMENT PRIMARY KEY,
 item_kind VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 resource_id BIGINT NOT NULL,
 edge VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 before_profile_id BIGINT NULL,before_owner BIGINT NULL,before_broker BIGINT NULL,before_deleted INT NULL,
 before_status VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NULL,
 after_profile_id BIGINT NULL,after_owner BIGINT NULL,after_broker BIGINT NULL,after_deleted INT NULL,
 after_status VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NULL,
 KEY ix_chr_life_resource(item_kind,resource_id,event_id), KEY ix_chr_life_before(before_owner,item_kind,resource_id),
 KEY ix_chr_life_after(after_owner,item_kind,resource_id),
 CONSTRAINT ck_chr_life_event CHECK (resource_id>0 AND item_kind IN ('PROFILE','INQUIRY') AND edge IN ('CREATED','CHANGED','REMOVED'))
) ENGINE=InnoDB;
CREATE TABLE customer_hr_lifecycle_terminal (
 event_id BIGINT PRIMARY KEY,
 item_kind VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 resource_id BIGINT NOT NULL,company_id BIGINT NOT NULL,original_store_id BIGINT NOT NULL,
 actor_user_id BIGINT NOT NULL,broker_id BIGINT NOT NULL,
 ingress_body_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 signed_scope_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 UNIQUE KEY uq_chr_terminal_resource(item_kind,resource_id),
 CONSTRAINT fk_chr_terminal_event FOREIGN KEY(event_id) REFERENCES customer_hr_lifecycle_event(event_id),
 CONSTRAINT ck_chr_terminal_exact CHECK (resource_id>0 AND company_id>0 AND original_store_id>0 AND actor_user_id>0 AND broker_id>0)
) ENGINE=InnoDB;
CREATE TRIGGER chr_life_profile_insert AFTER INSERT ON customer_profile FOR EACH ROW
 INSERT INTO customer_hr_lifecycle_event(item_kind,resource_id,edge,before_profile_id,before_owner,before_broker,before_deleted,before_status,
  after_profile_id,after_owner,after_broker,after_deleted,after_status)
 VALUES ('PROFILE',NEW.id,'CREATED',NULL,NULL,NULL,NULL,NULL,NEW.id,NEW.owner_user_id,NEW.broker_id,NEW.deleted,NULL);
CREATE TRIGGER chr_life_profile_update AFTER UPDATE ON customer_profile FOR EACH ROW
 INSERT INTO customer_hr_lifecycle_event(item_kind,resource_id,edge,before_profile_id,before_owner,before_broker,before_deleted,before_status,
  after_profile_id,after_owner,after_broker,after_deleted,after_status)
 VALUES ('PROFILE',NEW.id,'CHANGED',OLD.id,OLD.owner_user_id,OLD.broker_id,OLD.deleted,NULL,NEW.id,NEW.owner_user_id,NEW.broker_id,NEW.deleted,NULL);
CREATE TRIGGER chr_life_profile_delete AFTER DELETE ON customer_profile FOR EACH ROW
 INSERT INTO customer_hr_lifecycle_event(item_kind,resource_id,edge,before_profile_id,before_owner,before_broker,before_deleted,before_status,
  after_profile_id,after_owner,after_broker,after_deleted,after_status)
 VALUES ('PROFILE',OLD.id,'REMOVED',OLD.id,OLD.owner_user_id,OLD.broker_id,OLD.deleted,NULL,NULL,NULL,NULL,NULL,NULL);
CREATE TRIGGER chr_life_inquiry_insert AFTER INSERT ON customer_listing_inquiry FOR EACH ROW
 INSERT INTO customer_hr_lifecycle_event(item_kind,resource_id,edge,before_profile_id,before_owner,before_broker,before_deleted,before_status,
  after_profile_id,after_owner,after_broker,after_deleted,after_status)
 VALUES ('INQUIRY',NEW.id,'CREATED',NULL,NULL,NULL,NULL,NULL,NEW.customer_id,NEW.owner_user_id,NEW.broker_id,NEW.deleted,NEW.status);
CREATE TRIGGER chr_life_inquiry_update AFTER UPDATE ON customer_listing_inquiry FOR EACH ROW
 INSERT INTO customer_hr_lifecycle_event(item_kind,resource_id,edge,before_profile_id,before_owner,before_broker,before_deleted,before_status,
  after_profile_id,after_owner,after_broker,after_deleted,after_status)
 VALUES ('INQUIRY',NEW.id,'CHANGED',OLD.customer_id,OLD.owner_user_id,OLD.broker_id,OLD.deleted,OLD.status,NEW.customer_id,NEW.owner_user_id,NEW.broker_id,NEW.deleted,NEW.status);
CREATE TRIGGER chr_life_inquiry_delete AFTER DELETE ON customer_listing_inquiry FOR EACH ROW
 INSERT INTO customer_hr_lifecycle_event(item_kind,resource_id,edge,before_profile_id,before_owner,before_broker,before_deleted,before_status,
  after_profile_id,after_owner,after_broker,after_deleted,after_status)
 VALUES ('INQUIRY',OLD.id,'REMOVED',OLD.customer_id,OLD.owner_user_id,OLD.broker_id,OLD.deleted,OLD.status,NULL,NULL,NULL,NULL,NULL);
