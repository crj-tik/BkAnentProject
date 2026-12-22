-- 仅隔离：本人确认和原门店只写同侧快照，协作方保持原历史身份与期限。
CREATE TABLE listing_hr_collaboration_side (
 collaboration_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 collaboration_version BIGINT NOT NULL,side_name VARCHAR(8) NOT NULL,actor_user_id BIGINT NOT NULL,broker_id BIGINT NOT NULL,
 company_id BIGINT NOT NULL,original_store BIGINT NOT NULL,confirmed_ms BIGINT NOT NULL,party_digest CHAR(64) NOT NULL,
 command_key VARCHAR(96) NOT NULL,ingress_digest CHAR(64) NOT NULL,authority_digest CHAR(64) NOT NULL,pair_digest CHAR(64) NOT NULL,
 PRIMARY KEY(collaboration_id,side_name),FOREIGN KEY(collaboration_id) REFERENCES listing_signing_collaboration(collaboration_id),
 CHECK(side_name IN ('buyer','seller') AND collaboration_version=1 AND original_store>0 AND actor_user_id>0 AND broker_id>0 AND company_id>0)
) ENGINE=InnoDB;
