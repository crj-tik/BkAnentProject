-- 脱密经验是内部员工可用内容；运行时仍须真实当前公司身份。
-- 仅现有受管基础员工角色显式授普通查阅/本人反馈；不猜动态角色，不默认授权任何治理人。
USE bk_auth;
START TRANSACTION;
SELECT lock_id FROM auth_authorization_writer_lock WHERE lock_id=1 FOR UPDATE;
SET @review_experience_migration = NOT EXISTS (
    SELECT 1 FROM auth_authorization_migration WHERE migration_id='20261228_review_experience_authorization'
);
INSERT INTO auth_permission(permission_code,domain,operation,active,version)
SELECT p.permission_code,'business',p.operation,1,1 FROM (
    SELECT 'business.review.experience.read' permission_code,'review.experience.read' operation
    UNION ALL SELECT 'business.review.experience.feedback.own','review.experience.feedback.own'
    UNION ALL SELECT 'business.review.experience.governance.review','review.experience.governance.review'
) p WHERE @review_experience_migration
ON DUPLICATE KEY UPDATE active=1,version=version+1;
INSERT IGNORE INTO auth_role_permission(role_id,permission_code)
SELECT r.id,p.permission_code FROM auth_role r JOIN auth_permission p ON p.domain='business' AND p.active=1
WHERE @review_experience_migration AND r.active=1 AND r.deleted=0
AND BINARY r.role_code IN ('BROKER','MANAGER','ADMIN','PLATFORM_ADMIN')
AND p.permission_code IN ('business.review.experience.read','business.review.experience.feedback.own');
UPDATE auth_user_authorization_state SET permission_revision=permission_revision+1,updated_at=CURRENT_TIMESTAMP(6)
WHERE @review_experience_migration;
INSERT INTO auth_authorization_outbox(event_id,affected_users,revisions,reason)
SELECT CONCAT('review-experience-auth-',s.user_id),CONCAT('[',s.user_id,']'),
    JSON_ARRAY(JSON_OBJECT('userId',s.user_id,'permissionRevision',s.permission_revision,
                           'credentialEpoch',s.credential_epoch,'status',s.status)),'CATALOG_CHANGE'
FROM auth_user_authorization_state s WHERE @review_experience_migration;
INSERT INTO auth_authorization_migration(migration_id)
SELECT '20261228_review_experience_authorization' WHERE @review_experience_migration;
COMMIT;
