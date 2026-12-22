-- 隔离专用：原生办件实际提交时的店范围，与同案 PREPARE 使用同一 actor 锁；不回填旧记录。
CREATE TABLE agent_hr_scope_actor_lock (actor_id BIGINT NOT NULL PRIMARY KEY) ENGINE=InnoDB;
CREATE TABLE agent_hr_scope_admission (
 kind VARCHAR(40) NOT NULL, entry_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,actor_id BIGINT NOT NULL,
 company_id BIGINT NOT NULL,original_store BIGINT NOT NULL,ingress_digest CHAR(64) NOT NULL,
 PRIMARY KEY(kind,entry_id),KEY ix_agent_hr_scope_actor(actor_id,company_id,original_store),
 CHECK(actor_id>0 AND company_id>0 AND original_store>0)
) ENGINE=InnoDB;
CREATE TABLE agent_hr_scope_reservation (
 actor_id BIGINT NOT NULL,company_id BIGINT NOT NULL,original_store BIGINT NOT NULL,
 case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,version_no BIGINT NOT NULL,
 target_digest CHAR(64) NOT NULL,prepared_digest CHAR(64) NOT NULL,
 PRIMARY KEY(actor_id,company_id,original_store),UNIQUE(case_ref,version_no),
 FOREIGN KEY(actor_id) REFERENCES agent_hr_scope_actor_lock(actor_id)
) ENGINE=InnoDB;
