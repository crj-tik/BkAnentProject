-- Register the administrator delist operation. Operation and resource grants are managed separately.
USE bk_auth;
START TRANSACTION;
SELECT lock_id FROM auth_authorization_writer_lock WHERE lock_id=1 FOR UPDATE;
SET @listing_delist_catalog = NOT EXISTS (
    SELECT 1 FROM auth_authorization_migration WHERE migration_id='20261203_listing_admin_delist_authorization'
);
INSERT IGNORE INTO auth_permission (permission_code,domain,operation,active,version)
SELECT 'listing.delist.admin','listing','delist.admin',1,1 WHERE @listing_delist_catalog;
UPDATE auth_user_authorization_state SET permission_revision=permission_revision+1,updated_at=CURRENT_TIMESTAMP(6)
WHERE @listing_delist_catalog;
INSERT INTO auth_authorization_outbox(event_id,affected_users,revisions,reason)
SELECT CONCAT('listing-delist-catalog-',s.user_id),CONCAT('[',s.user_id,']'),
       JSON_ARRAY(JSON_OBJECT('userId',s.user_id,'permissionRevision',s.permission_revision,
                              'credentialEpoch',s.credential_epoch,'status',s.status)), 'CATALOG_CHANGE'
FROM auth_user_authorization_state s WHERE @listing_delist_catalog;
INSERT INTO auth_authorization_migration(migration_id)
SELECT '20261203_listing_admin_delist_authorization' WHERE @listing_delist_catalog;
COMMIT;
