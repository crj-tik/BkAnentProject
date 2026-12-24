-- 只登记明确跨场次撤票权限，不向现有角色或用户默认授予。
USE bk_auth;
START TRANSACTION;
SELECT lock_id FROM auth_authorization_writer_lock WHERE lock_id=1 FOR UPDATE;
SET @interview_revoke_catalog = NOT EXISTS (
    SELECT 1 FROM auth_authorization_migration
    WHERE migration_id='20261224_interview_credential_revoke_all_auth'
);
-- 若目标出现同名未受管定义，显式失败，不覆盖或延续不明授权。
INSERT INTO auth_permission(permission_code,domain,operation,active,version)
SELECT 'interview.credential.revoke.all','interview','credential.revoke.all',1,1
WHERE @interview_revoke_catalog;
UPDATE auth_user_authorization_state SET permission_revision=permission_revision+1,
    updated_at=CURRENT_TIMESTAMP(6) WHERE @interview_revoke_catalog;
INSERT INTO auth_authorization_outbox(event_id,affected_users,revisions,reason)
SELECT CONCAT('interview-credential-revoke-all-',s.user_id),CONCAT('[',s.user_id,']'),
    JSON_ARRAY(JSON_OBJECT('userId',s.user_id,'permissionRevision',s.permission_revision,
      'credentialEpoch',s.credential_epoch,'status',s.status)),'CATALOG_CHANGE'
FROM auth_user_authorization_state s WHERE @interview_revoke_catalog;
INSERT INTO auth_authorization_migration(migration_id)
SELECT '20261224_interview_credential_revoke_all_auth' WHERE @interview_revoke_catalog;
COMMIT;
