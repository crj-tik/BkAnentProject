-- 仅新增明确可配置的纯生成权限目录，不向任何角色或用户默认授予。
USE bk_auth;
START TRANSACTION;
SELECT lock_id FROM auth_authorization_writer_lock WHERE lock_id=1 FOR UPDATE;
INSERT INTO auth_permission(permission_code,domain,operation,active,version)
SELECT 'marketing.draft.generate.own','marketing','draft.generate.own',1,1
WHERE NOT EXISTS(SELECT 1 FROM auth_permission WHERE permission_code='marketing.draft.generate.own');
INSERT IGNORE INTO auth_authorization_migration(migration_id)
VALUES('20261230_studio_v3_marketing_generation_permission');
COMMIT;
