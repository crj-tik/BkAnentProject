-- 签约前费率申请/审批独立四权；显式角色配置，不从管理名称、组织或旧佣金异议权继承。
USE bk_auth;
START TRANSACTION;
SELECT lock_id FROM auth_authorization_writer_lock WHERE lock_id = 1 FOR UPDATE;
SET @listing_rate_migration = NOT EXISTS (
    SELECT 1 FROM auth_authorization_migration WHERE migration_id = '20261228_listing_commission_rate_authorization'
);
INSERT INTO auth_permission(permission_code,domain,operation,active,version)
SELECT contracts.permission_code,'listing',contracts.operation,1,1 FROM (
    SELECT 'listing.commission.rate.read.own' permission_code,'commission.rate.read.own' operation
    UNION ALL SELECT 'listing.commission.rate.request.own','commission.rate.request.own'
    UNION ALL SELECT 'listing.commission.rate.read.store','commission.rate.read.store'
    UNION ALL SELECT 'listing.commission.rate.review.store','commission.rate.review.store'
) contracts WHERE @listing_rate_migration
ON DUPLICATE KEY UPDATE active=1,version=version+1;
INSERT IGNORE INTO auth_role_permission(role_id,permission_code)
SELECT r.id,p.permission_code FROM auth_role r JOIN auth_permission p ON p.domain='listing' AND p.active=1
WHERE @listing_rate_migration AND (
    (BINARY r.role_code=BINARY 'BROKER' AND p.permission_code IN
        ('listing.commission.rate.read.own','listing.commission.rate.request.own'))
    OR (BINARY r.role_code=BINARY 'MANAGER' AND p.permission_code IN
        ('listing.commission.rate.read.store','listing.commission.rate.review.store'))
);
UPDATE auth_user_authorization_state SET permission_revision=permission_revision+1,updated_at=CURRENT_TIMESTAMP(6)
WHERE @listing_rate_migration;
INSERT INTO auth_authorization_outbox(event_id,affected_users,revisions,reason)
SELECT CONCAT('listing-commission-rate-auth-',s.user_id),CONCAT('[',s.user_id,']'),
    JSON_ARRAY(JSON_OBJECT('userId',s.user_id,'permissionRevision',s.permission_revision,
                           'credentialEpoch',s.credential_epoch,'status',s.status)),'CATALOG_CHANGE'
FROM auth_user_authorization_state s WHERE @listing_rate_migration;
INSERT INTO auth_authorization_migration(migration_id)
SELECT '20261228_listing_commission_rate_authorization' WHERE @listing_rate_migration;
COMMIT;
