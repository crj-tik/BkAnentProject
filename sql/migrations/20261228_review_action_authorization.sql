-- 只按用户明确审批的角色配置：经理本店复盘，经理和经纪人本人行动。
-- 旧全店反馈权限保留目录历史但退役，不再用于代替被指定的真实行动负责人。
USE bk_auth;
START TRANSACTION;
SELECT lock_id FROM auth_authorization_writer_lock WHERE lock_id=1 FOR UPDATE;
SET @review_action_migration = NOT EXISTS (
    SELECT 1 FROM auth_authorization_migration WHERE migration_id='20261228_review_action_authorization'
);
INSERT INTO auth_permission(permission_code,domain,operation,active,version)
SELECT p.permission_code,'business',p.operation,1,1 FROM (
    SELECT 'business.review.action.read.own' permission_code,'review.action.read.own' operation
    UNION ALL SELECT 'business.review.action.feedback.own','review.action.feedback.own'
) p WHERE @review_action_migration
ON DUPLICATE KEY UPDATE active=1,version=version+1;
INSERT IGNORE INTO auth_role_permission(role_id,permission_code)
SELECT r.id,p.permission_code FROM auth_role r JOIN auth_permission p ON p.domain='business' AND p.active=1
WHERE @review_action_migration AND r.active=1 AND r.deleted=0 AND (
    (BINARY r.role_code=BINARY 'BROKER' AND p.permission_code IN
      ('business.review.action.read.own','business.review.action.feedback.own'))
    OR (BINARY r.role_code=BINARY 'MANAGER' AND p.permission_code IN
      ('business.review.action.read.own','business.review.action.feedback.own','business.review.create.store','business.review.read.store',
       'business.review.plan.write.store','business.review.plan.confirm.store','business.review.observation.read.store'))
);
DELETE FROM auth_role_permission WHERE @review_action_migration AND BINARY permission_code IN ('business.review.action.feedback.store');
UPDATE auth_permission SET active=0,version=version+1
WHERE @review_action_migration AND permission_code='business.review.action.feedback.store' AND active=1;
UPDATE auth_user_authorization_state SET permission_revision=permission_revision+1,updated_at=CURRENT_TIMESTAMP(6)
WHERE @review_action_migration;
INSERT INTO auth_authorization_outbox(event_id,affected_users,revisions,reason)
SELECT CONCAT('review-action-auth-',s.user_id),CONCAT('[',s.user_id,']'),
    JSON_ARRAY(JSON_OBJECT('userId',s.user_id,'permissionRevision',s.permission_revision,
                           'credentialEpoch',s.credential_epoch,'status',s.status)),'CATALOG_CHANGE'
FROM auth_user_authorization_state s WHERE @review_action_migration;
INSERT INTO auth_authorization_migration(migration_id)
SELECT '20261228_review_action_authorization' WHERE @review_action_migration;
COMMIT;
