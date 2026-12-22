-- 只登记两种办结后作废权限，不向现有角色追加授予。
USE bk_auth;

START TRANSACTION;
SELECT lock_id FROM auth_authorization_writer_lock WHERE lock_id = 1 FOR UPDATE;

SET @listing_transfer_void_migration = NOT EXISTS (
    SELECT 1 FROM auth_authorization_migration
    WHERE migration_id = '20261223_listing_transfer_void_authorization'
);

INSERT INTO auth_permission (permission_code, domain, operation, active, version)
SELECT contracts.permission_code, contracts.domain, contracts.operation, 1, 1 FROM (
    SELECT 'listing.transfer.void.initiate' permission_code, 'listing' domain, 'transfer.void.initiate' operation
    UNION ALL SELECT 'listing.transfer.void.confirm', 'listing', 'transfer.void.confirm'
) contracts WHERE @listing_transfer_void_migration
ON DUPLICATE KEY UPDATE active = 1, version = version + 1;

UPDATE auth_user_authorization_state
SET permission_revision = permission_revision + 1,
    updated_at = CURRENT_TIMESTAMP(6)
WHERE @listing_transfer_void_migration;

INSERT INTO auth_authorization_outbox (event_id, affected_users, revisions, reason)
SELECT CONCAT('listing-transfer-void-auth-', s.user_id),
       CONCAT('[', s.user_id, ']'),
       JSON_ARRAY(JSON_OBJECT('userId', s.user_id,
                              'permissionRevision', s.permission_revision,
                              'credentialEpoch', s.credential_epoch,
                              'status', s.status)),
       'CATALOG_CHANGE'
FROM auth_user_authorization_state s
WHERE @listing_transfer_void_migration;

INSERT INTO auth_authorization_migration (migration_id)
SELECT '20261223_listing_transfer_void_authorization' WHERE @listing_transfer_void_migration;
COMMIT;
