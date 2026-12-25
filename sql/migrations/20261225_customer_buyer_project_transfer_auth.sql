-- 独立转交只按实际角色权限配置，不自动授予管理员、全部客户读取或HR角色。
USE bk_auth;
START TRANSACTION;
SELECT lock_id FROM auth_authorization_writer_lock WHERE lock_id=1 FOR UPDATE;
SET @buyer_project_transfer_catalog = NOT EXISTS (
 SELECT 1 FROM auth_authorization_migration WHERE migration_id='20261225_customer_buyer_project_transfer_auth');
INSERT INTO auth_permission(permission_code,domain,operation,active,version)
SELECT 'customer.buyer.project.transfer','customer','buyer.project.transfer',1,1 WHERE @buyer_project_transfer_catalog;
UPDATE auth_user_authorization_state SET permission_revision=permission_revision+1,updated_at=CURRENT_TIMESTAMP(6) WHERE @buyer_project_transfer_catalog;
INSERT INTO auth_authorization_outbox(event_id,affected_users,revisions,reason)
SELECT CONCAT('customer-buyer-project-transfer-',s.user_id),CONCAT('[',s.user_id,']'),
 JSON_ARRAY(JSON_OBJECT('userId',s.user_id,'permissionRevision',s.permission_revision,'credentialEpoch',s.credential_epoch,'status',s.status)),'CATALOG_CHANGE'
FROM auth_user_authorization_state s WHERE @buyer_project_transfer_catalog;
INSERT INTO auth_authorization_migration(migration_id)
SELECT '20261225_customer_buyer_project_transfer_auth' WHERE @buyer_project_transfer_catalog;
COMMIT;
