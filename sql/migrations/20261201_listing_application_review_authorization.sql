-- Register the exact operation only. No automatic role grant or per-resource scope.
USE bk_auth;
START TRANSACTION;
SELECT lock_id FROM auth_authorization_writer_lock WHERE lock_id=1 FOR UPDATE;
SET @listing_review_catalog = NOT EXISTS (
    SELECT 1 FROM auth_authorization_migration WHERE migration_id='20261201_listing_application_review_authorization'
);
INSERT IGNORE INTO auth_permission (permission_code,domain,operation,active,version)
SELECT 'listing.application.review','listing','application.review',1,1 WHERE @listing_review_catalog;
UPDATE auth_user_authorization_state SET permission_revision=permission_revision+1,updated_at=CURRENT_TIMESTAMP(6)
WHERE @listing_review_catalog;
INSERT INTO auth_authorization_outbox(event_id,affected_users,revisions,reason)
SELECT CONCAT('listing-review-catalog-',s.user_id),CONCAT('[',s.user_id,']'),
       JSON_ARRAY(JSON_OBJECT('userId',s.user_id,'permissionRevision',s.permission_revision,
                              'credentialEpoch',s.credential_epoch,'status',s.status)), 'CATALOG_CHANGE'
FROM auth_user_authorization_state s WHERE @listing_review_catalog;
INSERT INTO auth_authorization_migration(migration_id)
SELECT '20261201_listing_application_review_authorization' WHERE @listing_review_catalog;
COMMIT;
