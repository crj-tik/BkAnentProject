-- 显式配置本人、本店与同店排行权限；公司范围只登记目录，不自动授权任何角色。
USE bk_auth;
START TRANSACTION;
SELECT lock_id FROM auth_authorization_writer_lock WHERE lock_id = 1 FOR UPDATE;
SET @sales_report_migration = NOT EXISTS (
    SELECT 1 FROM auth_authorization_migration WHERE migration_id = '20261228_sales_report_authorization'
);
INSERT INTO auth_permission(permission_code,domain,operation,active,version)
SELECT contracts.permission_code,'business',contracts.operation,1,1 FROM (
    SELECT 'business.sales.report.read.own' permission_code,'sales.report.read.own' operation
    UNION ALL SELECT 'business.sales.report.read.store','sales.report.read.store'
    UNION ALL SELECT 'business.sales.report.read.all','sales.report.read.all'
    UNION ALL SELECT 'business.sales.ranking.read.store','sales.ranking.read.store'
) contracts WHERE @sales_report_migration
ON DUPLICATE KEY UPDATE active=1,version=version+1;
INSERT IGNORE INTO auth_role_permission(role_id,permission_code)
SELECT r.id,p.permission_code FROM auth_role r JOIN auth_permission p ON p.domain='business' AND p.active=1
WHERE @sales_report_migration AND (
    (BINARY r.role_code=BINARY 'BROKER' AND p.permission_code IN
     ('business.sales.report.read.own','business.sales.ranking.read.store'))
    OR (BINARY r.role_code=BINARY 'MANAGER' AND p.permission_code IN ('business.sales.report.read.own','business.sales.report.read.store','business.sales.ranking.read.store'))
);
UPDATE auth_user_authorization_state SET permission_revision=permission_revision+1,updated_at=CURRENT_TIMESTAMP(6)
WHERE @sales_report_migration;
INSERT INTO auth_authorization_outbox(event_id,affected_users,revisions,reason)
SELECT CONCAT('sales-report-auth-',s.user_id),CONCAT('[',s.user_id,']'),
    JSON_ARRAY(JSON_OBJECT('userId',s.user_id,'permissionRevision',s.permission_revision,
                           'credentialEpoch',s.credential_epoch,'status',s.status)),'CATALOG_CHANGE'
FROM auth_user_authorization_state s WHERE @sales_report_migration;
INSERT INTO auth_authorization_migration(migration_id)
SELECT '20261228_sales_report_authorization' WHERE @sales_report_migration;
COMMIT;
