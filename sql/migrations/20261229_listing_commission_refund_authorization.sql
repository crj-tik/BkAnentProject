-- 佣金退款本人读/申请/登记、店级读/审批独立五权；不继承管理员、旧费率或佣金异议权。
USE bk_auth;
START TRANSACTION;
SELECT lock_id FROM auth_authorization_writer_lock WHERE lock_id = 1 FOR UPDATE;
SET @listing_refund_migration = NOT EXISTS (
    SELECT 1 FROM auth_authorization_migration WHERE migration_id = '20261229_listing_commission_refund_authorization'
);
INSERT INTO auth_permission(permission_code,domain,operation,active,version)
SELECT contracts.permission_code,'listing',contracts.operation,1,1 FROM (
    SELECT 'listing.commission.refund.read.own' permission_code,'commission.refund.read.own' operation
    UNION ALL SELECT 'listing.commission.refund.request.own','commission.refund.request.own'
    UNION ALL SELECT 'listing.commission.refund.register.own','commission.refund.register.own'
    UNION ALL SELECT 'listing.commission.refund.read.store','commission.refund.read.store'
    UNION ALL SELECT 'listing.commission.refund.review.store','commission.refund.review.store'
) contracts WHERE @listing_refund_migration
ON DUPLICATE KEY UPDATE active=1,version=version+1;
INSERT IGNORE INTO auth_role_permission(role_id,permission_code)
SELECT r.id,p.permission_code FROM auth_role r JOIN auth_permission p ON p.domain='listing' AND p.active=1
WHERE @listing_refund_migration AND (
    (BINARY r.role_code=BINARY 'BROKER' AND p.permission_code IN
        ('listing.commission.refund.read.own','listing.commission.refund.request.own','listing.commission.refund.register.own'))
    OR (BINARY r.role_code=BINARY 'MANAGER' AND p.permission_code IN
        ('listing.commission.refund.read.store','listing.commission.refund.review.store'))
);
UPDATE auth_user_authorization_state SET permission_revision=permission_revision+1,updated_at=CURRENT_TIMESTAMP(6)
WHERE @listing_refund_migration;
INSERT INTO auth_authorization_outbox(event_id,affected_users,revisions,reason)
SELECT CONCAT('listing-commission-refund-auth-',s.user_id),CONCAT('[',s.user_id,']'),
    JSON_ARRAY(JSON_OBJECT('userId',s.user_id,'permissionRevision',s.permission_revision,
                           'credentialEpoch',s.credential_epoch,'status',s.status)),'CATALOG_CHANGE'
FROM auth_user_authorization_state s WHERE @listing_refund_migration;
INSERT INTO auth_authorization_migration(migration_id)
SELECT '20261229_listing_commission_refund_authorization' WHERE @listing_refund_migration;
COMMIT;
