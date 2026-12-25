-- 只登记专属发起校正能力，不给既有用户或任何角色默认授权。
USE bk_auth;
START TRANSACTION;
SELECT lock_id FROM auth_authorization_writer_lock WHERE lock_id=1 FOR UPDATE;
SET @shared_contact_catalog = NOT EXISTS (
 SELECT 1 FROM auth_authorization_migration WHERE migration_id='20261225_customer_shared_owner_contact_auth');
INSERT INTO auth_permission(permission_code,domain,operation,active,version)
SELECT 'customer.owner.contact.update.own','customer','owner.contact.update.own',1,1 WHERE @shared_contact_catalog
UNION ALL SELECT 'customer.owner.contact.update.all','customer','owner.contact.update.all',1,1 WHERE @shared_contact_catalog;
UPDATE auth_user_authorization_state SET permission_revision=permission_revision+1,updated_at=CURRENT_TIMESTAMP(6) WHERE @shared_contact_catalog;
INSERT INTO auth_authorization_outbox(event_id,affected_users,revisions,reason)
SELECT CONCAT('customer-shared-owner-contact-',s.user_id),CONCAT('[',s.user_id,']'),
 JSON_ARRAY(JSON_OBJECT('userId',s.user_id,'permissionRevision',s.permission_revision,'credentialEpoch',s.credential_epoch,'status',s.status)),'CATALOG_CHANGE'
FROM auth_user_authorization_state s WHERE @shared_contact_catalog;
INSERT INTO auth_authorization_migration(migration_id)
SELECT '20261225_customer_shared_owner_contact_auth' WHERE @shared_contact_catalog;
COMMIT;
