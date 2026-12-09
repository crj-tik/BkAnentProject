-- Register restricted appointment permissions only; no existing role receives the operation.
USE bk_auth;

START TRANSACTION;
SELECT lock_id FROM auth_authorization_writer_lock WHERE lock_id = 1 FOR UPDATE;

-- An earlier failed rehearsal may have committed catalog changes under a duplicated suffix before manifest verification.
-- Preserve its effects and normalize the receipt without replaying revisions or reusing the auth outbox event ID.
INSERT IGNORE INTO auth_authorization_migration (migration_id)
SELECT '20261209_listing_viewing_appointment_authorization'
FROM auth_authorization_migration
WHERE migration_id = '20261209_listing_viewing_appointment_authorization_authorization';

SET @listing_viewing_appointment_authorization_migration = NOT EXISTS (
    SELECT 1 FROM auth_authorization_migration
    WHERE migration_id = '20261209_listing_viewing_appointment_authorization'
);

INSERT INTO auth_permission (permission_code, domain, operation, active, version)
SELECT contracts.permission_code, contracts.domain, contracts.operation, 1, 1 FROM (
    SELECT 'listing.viewing.appointment.write.own' permission_code, 'listing' domain, 'viewing.appointment.write.own' operation
    UNION ALL SELECT 'customer.viewing.appointment.source.own', 'customer', 'viewing.appointment.source.own'
) contracts WHERE @listing_viewing_appointment_authorization_migration
ON DUPLICATE KEY UPDATE active = 1, version = version + 1;

UPDATE auth_user_authorization_state
SET permission_revision = permission_revision + 1,
    updated_at = CURRENT_TIMESTAMP(6)
WHERE @listing_viewing_appointment_authorization_migration;

INSERT INTO auth_authorization_outbox (event_id, affected_users, revisions, reason)
SELECT CONCAT('listing-appointment-auth-', s.user_id),
       CONCAT('[', s.user_id, ']'),
       JSON_ARRAY(JSON_OBJECT('userId', s.user_id,
                              'permissionRevision', s.permission_revision,
                              'credentialEpoch', s.credential_epoch,
                              'status', s.status)),
       'CATALOG_CHANGE'
FROM auth_user_authorization_state s
WHERE @listing_viewing_appointment_authorization_migration;

INSERT INTO auth_authorization_migration (migration_id)
SELECT '20261209_listing_viewing_appointment_authorization' WHERE @listing_viewing_appointment_authorization_migration;
COMMIT;
