-- Register independent pilot permissions only. Do not grant them to any role by default.
USE bk_auth;

START TRANSACTION;
SELECT lock_id FROM auth_authorization_writer_lock WHERE lock_id = 1 FOR UPDATE;

SET @viewing_feedback_migration = NOT EXISTS (
    SELECT 1 FROM auth_authorization_migration
    WHERE migration_id = '20261210_customer_temporary_actual_viewing_feedback_auth'
);

INSERT INTO auth_permission (permission_code, domain, operation, active, version)
SELECT contracts.permission_code, contracts.domain, contracts.operation, 1, 1 FROM (
    SELECT 'customer.viewing.feedback.confirm.temporary.own' permission_code, 'customer' domain, 'viewing.feedback.confirm.temporary.own' operation
) contracts WHERE @viewing_feedback_migration
ON DUPLICATE KEY UPDATE active = 1, version = version + 1;


UPDATE auth_user_authorization_state
SET permission_revision = permission_revision + 1,
    updated_at = CURRENT_TIMESTAMP(6)
WHERE @viewing_feedback_migration;

INSERT INTO auth_authorization_outbox (event_id, affected_users, revisions, reason)
SELECT CONCAT('customer-temp-feedback-auth-', s.user_id),
       CONCAT('[', s.user_id, ']'),
       JSON_ARRAY(JSON_OBJECT('userId', s.user_id,
                              'permissionRevision', s.permission_revision,
                              'credentialEpoch', s.credential_epoch,
                              'status', s.status)),
       'CATALOG_CHANGE'
FROM auth_user_authorization_state s
WHERE @viewing_feedback_migration;

INSERT INTO auth_authorization_migration (migration_id)
SELECT '20261210_customer_temporary_actual_viewing_feedback_auth' WHERE @viewing_feedback_migration;
COMMIT;
