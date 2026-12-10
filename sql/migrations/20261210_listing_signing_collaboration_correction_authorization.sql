-- 仅登记双经纪补正快照的发起和查阅动作，不给任何历史角色自动授权。
USE bk_auth;

START TRANSACTION;
SELECT lock_id FROM auth_authorization_writer_lock WHERE lock_id = 1 FOR UPDATE;

SET @listing_signing_collab_correction_migration = NOT EXISTS (
    SELECT 1 FROM auth_authorization_migration
    WHERE migration_id = '20261210_listing_signing_collab_correction_auth'
);

INSERT INTO auth_permission (permission_code, domain, operation, active, version)
SELECT contracts.permission_code, contracts.domain, contracts.operation, 1, 1 FROM (
    SELECT 'listing.signing.collaboration.correction.prepare.own' permission_code, 'listing' domain, 'signing.collaboration.correction.prepare.own' operation
    UNION ALL SELECT 'listing.signing.collaboration.correction.read.own', 'listing', 'signing.collaboration.correction.read.own'
) contracts WHERE @listing_signing_collab_correction_migration
ON DUPLICATE KEY UPDATE active = 1, version = version + 1;

UPDATE auth_user_authorization_state
SET permission_revision = permission_revision + 1,
    updated_at = CURRENT_TIMESTAMP(6)
WHERE @listing_signing_collab_correction_migration;

INSERT INTO auth_authorization_outbox (event_id, affected_users, revisions, reason)
SELECT CONCAT('listing-sign-collab-corr-auth-', s.user_id),
       CONCAT('[', s.user_id, ']'),
       JSON_ARRAY(JSON_OBJECT('userId', s.user_id,
                              'permissionRevision', s.permission_revision,
                              'credentialEpoch', s.credential_epoch,
                              'status', s.status)),
       'CATALOG_CHANGE'
FROM auth_user_authorization_state s
WHERE @listing_signing_collab_correction_migration;

INSERT INTO auth_authorization_migration (migration_id)
SELECT '20261210_listing_signing_collab_correction_auth' WHERE @listing_signing_collab_correction_migration;
COMMIT;
