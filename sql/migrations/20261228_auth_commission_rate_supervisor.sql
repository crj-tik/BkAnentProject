-- 门店经理直属上级仅为费率审批的明确生效关系；配置和独立复核都不自动向任何角色授予。
USE bk_auth;
CREATE TABLE IF NOT EXISTS auth_listing_commission_rate_supervisor (
 relation_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
 relation_version BIGINT NOT NULL, company_id BIGINT NOT NULL, manager_user_id BIGINT NOT NULL,
 store_org_id BIGINT NOT NULL, store_business_id BIGINT NOT NULL, store_membership_id BIGINT NOT NULL, store_mapping_version BIGINT NOT NULL,
 supervisor_user_id BIGINT NOT NULL, status VARCHAR(32) NOT NULL,
 valid_from_ms BIGINT NOT NULL, valid_until_ms BIGINT NOT NULL,
 operation_kind VARCHAR(12) NOT NULL, prior_relation_id CHAR(36) NULL, prior_relation_version BIGINT NOT NULL,
 configured_by BIGINT NOT NULL, config_permission_revision BIGINT NOT NULL, config_event_id CHAR(36) NOT NULL,
 reviewed_by BIGINT NULL, review_permission_revision BIGINT NULL, review_event_id CHAR(36) NULL,
 created_ms BIGINT NOT NULL, reviewed_ms BIGINT NULL,
 proposal_hash CHAR(64) NOT NULL, request_id VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 command_hash CHAR(64) NOT NULL, reason VARCHAR(500) NOT NULL,
 review_request_id VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NULL,
 review_command_hash CHAR(64) NULL, review_reason VARCHAR(500) NULL, review_approved BOOLEAN NULL,
 UNIQUE KEY uk_rate_supervisor_version(company_id,manager_user_id,relation_version),
 UNIQUE KEY uk_rate_supervisor_config_key(configured_by,request_id),
 UNIQUE KEY uk_rate_supervisor_review_key(reviewed_by,review_request_id),
 KEY ix_rate_supervisor_current(company_id,manager_user_id,status,valid_from_ms,valid_until_ms),
 KEY ix_rate_supervisor_superior(company_id,supervisor_user_id,status),
 CHECK(relation_version>0 AND company_id>0 AND manager_user_id>0 AND supervisor_user_id>0 AND manager_user_id<>supervisor_user_id),
 CHECK(store_org_id>0 AND store_business_id>0 AND store_membership_id>0 AND store_mapping_version>0),
 CHECK(valid_from_ms>=0 AND valid_until_ms>valid_from_ms AND (prior_relation_id IS NULL AND prior_relation_version=0 OR prior_relation_id IS NOT NULL AND prior_relation_version>0)),
 CHECK(operation_kind IN ('ASSIGN','REVOKE') AND status IN ('PENDING','ACTIVE','REJECTED','SUPERSEDED','REVOKED','REVOCATION_APPLIED','STALE')),
 CHECK(reviewed_by IS NULL OR reviewed_by<>configured_by),
 CHECK(configured_by<>manager_user_id AND configured_by<>supervisor_user_id),
 CHECK(reviewed_by IS NULL OR reviewed_by<>manager_user_id AND reviewed_by<>supervisor_user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
START TRANSACTION;
SELECT lock_id FROM auth_authorization_writer_lock WHERE lock_id=1 FOR UPDATE;
SET @rate_supervisor_migration=NOT EXISTS(SELECT 1 FROM auth_authorization_migration WHERE migration_id='20261228_auth_commission_rate_supervisor');
INSERT INTO auth_permission(permission_code,domain,operation,active,version)
SELECT p.permission_code,p.domain,p.operation,1,1 FROM (
 SELECT 'auth.commission.rate.supervisor.configure' permission_code,'auth' domain,'commission.rate.supervisor.configure' operation
 UNION ALL SELECT 'auth.commission.rate.supervisor.review','auth','commission.rate.supervisor.review'
 UNION ALL SELECT 'listing.commission.rate.read.supervisor','listing','commission.rate.read.supervisor'
 UNION ALL SELECT 'listing.commission.rate.review.supervisor','listing','commission.rate.review.supervisor'
) p WHERE @rate_supervisor_migration
ON DUPLICATE KEY UPDATE active=1,version=version+1;
-- 新权点不向管理员、门店经理或其他角色添加默认授权。
UPDATE auth_user_authorization_state SET permission_revision=permission_revision+1,updated_at=CURRENT_TIMESTAMP(6)
WHERE @rate_supervisor_migration;
INSERT INTO auth_authorization_outbox(event_id,affected_users,revisions,reason)
SELECT CONCAT('rate-supervisor-auth-',s.user_id),CONCAT('[',s.user_id,']'),
 JSON_ARRAY(JSON_OBJECT('userId',s.user_id,'permissionRevision',s.permission_revision,'credentialEpoch',s.credential_epoch,'status',s.status)),'CATALOG_CHANGE'
FROM auth_user_authorization_state s WHERE @rate_supervisor_migration;
INSERT INTO auth_authorization_migration(migration_id) SELECT '20261228_auth_commission_rate_supervisor' WHERE @rate_supervisor_migration;
COMMIT;
