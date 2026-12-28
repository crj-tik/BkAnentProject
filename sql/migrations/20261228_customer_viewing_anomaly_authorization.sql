-- 仅向明确的门店经理角色配置既有异常实看只读专权；不按角色名称自动办理。
USE bk_auth;

START TRANSACTION;
SELECT lock_id FROM auth_authorization_writer_lock WHERE lock_id = 1 FOR UPDATE;

SET @viewing_anomaly_permission_migration = NOT EXISTS (
    SELECT 1 FROM auth_authorization_migration
    WHERE migration_id = '20261228_customer_viewing_anomaly_authorization'
);

INSERT INTO auth_permission (permission_code, domain, operation, active, version)
SELECT contracts.permission_code, contracts.domain, contracts.operation, 1, 1 FROM (
    SELECT 'customer.viewing.anomaly.read.exact' permission_code, 'customer' domain, 'viewing.anomaly.read.exact' operation
) contracts WHERE @viewing_anomaly_permission_migration
ON DUPLICATE KEY UPDATE active = 1, version = version + 1;

INSERT IGNORE INTO auth_role_permission(role_id, permission_code)
SELECT r.id, p.permission_code FROM auth_role r
JOIN auth_permission p ON p.domain = 'customer' AND p.active = 1
WHERE @viewing_anomaly_permission_migration AND BINARY r.role_code = BINARY 'MANAGER'
  AND p.permission_code = 'customer.viewing.anomaly.read.exact';

UPDATE auth_user_authorization_state
SET permission_revision = permission_revision + 1,
    updated_at = CURRENT_TIMESTAMP(6)
WHERE @viewing_anomaly_permission_migration;

INSERT INTO auth_authorization_outbox (event_id, affected_users, revisions, reason)
SELECT CONCAT('customer-viewing-anomaly-auth-', s.user_id),
       CONCAT('[', s.user_id, ']'),
       JSON_ARRAY(JSON_OBJECT('userId', s.user_id,
                              'permissionRevision', s.permission_revision,
                              'credentialEpoch', s.credential_epoch,
                              'status', s.status)),
       'CATALOG_CHANGE'
FROM auth_user_authorization_state s
WHERE @viewing_anomaly_permission_migration;

INSERT INTO auth_authorization_migration (migration_id)
SELECT '20261228_customer_viewing_anomaly_authorization' WHERE @viewing_anomaly_permission_migration;
COMMIT;
