-- 仅 HR 隔离原单据取证；同事务落库，既有历史、挂牌责任字段不改。
CREATE TABLE listing_hr_application_origin (
 application_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 listing_id BIGINT NOT NULL,submitted_version BIGINT NOT NULL,company_id BIGINT NOT NULL,original_store BIGINT NOT NULL,
 actor_user_id BIGINT NOT NULL,broker_id BIGINT NOT NULL,command_digest CHAR(64) NOT NULL,ingress_digest CHAR(64) NOT NULL,
 authority_digest CHAR(64) NOT NULL,listing_origin CHAR(64) NOT NULL,facts_digest CHAR(64) NOT NULL,PRIMARY KEY(application_id),
 FOREIGN KEY(application_id) REFERENCES listing_application(application_id),
 CHECK(listing_id>0 AND company_id>0 AND original_store>0 AND actor_user_id>0 AND broker_id>0)
) ENGINE=InnoDB;
