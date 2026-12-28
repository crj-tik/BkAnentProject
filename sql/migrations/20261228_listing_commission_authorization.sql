-- 新增佣金本人读、确认、异议和门店经理独立核查权限；管理员无自动授予。
USE bk_auth;
START TRANSACTION;
SELECT lock_id FROM auth_authorization_writer_lock WHERE lock_id = 1 FOR UPDATE;
SET @listing_commission_migration = NOT EXISTS (
    SELECT 1 FROM auth_authorization_migration WHERE migration_id = '20261228_listing_commission_authorization'
);
INSERT INTO auth_permission(permission_code,domain,operation,active,version)
SELECT contracts.permission_code,'listing',contracts.operation,1,1 FROM (
    SELECT 'listing.commission.read.own' permission_code,'commission.read.own' operation
    UNION ALL SELECT 'listing.commission.confirm.own','commission.confirm.own'
    UNION ALL SELECT 'listing.commission.issue.own','commission.issue.own'
    UNION ALL SELECT 'listing.commission.issue.review.store','commission.issue.review.store'
) contracts WHERE @listing_commission_migration
ON DUPLICATE KEY UPDATE active=1,version=version+1;
INSERT IGNORE INTO auth_role_permission(role_id,permission_code)
SELECT r.id,p.permission_code FROM auth_role r JOIN auth_permission p ON p.domain='listing' AND p.active=1
WHERE @listing_commission_migration AND (
    (BINARY r.role_code=BINARY 'BROKER' AND p.permission_code IN
     ('listing.commission.read.own','listing.commission.confirm.own','listing.commission.issue.own'))
    OR (BINARY r.role_code=BINARY 'MANAGER' AND p.permission_code='listing.commission.issue.review.store')
);
UPDATE auth_user_authorization_state SET permission_revision=permission_revision+1,updated_at=CURRENT_TIMESTAMP(6)
WHERE @listing_commission_migration;
INSERT INTO auth_authorization_outbox(event_id,affected_users,revisions,reason)
SELECT CONCAT('listing-commission-auth-',s.user_id),CONCAT('[',s.user_id,']'),
    JSON_ARRAY(JSON_OBJECT('userId',s.user_id,'permissionRevision',s.permission_revision,
                           'credentialEpoch',s.credential_epoch,'status',s.status)),'CATALOG_CHANGE'
FROM auth_user_authorization_state s WHERE @listing_commission_migration;
INSERT INTO auth_authorization_migration(migration_id)
SELECT '20261228_listing_commission_authorization' WHERE @listing_commission_migration;
COMMIT;
