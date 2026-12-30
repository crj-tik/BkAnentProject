-- 检查独立能力注册；角色绑定可由管理员另行变更，部署复核不要求给任何固定角色授权。
SELECT IF(
    (SELECT COUNT(*) FROM bk_auth.auth_permission
     WHERE permission_code='marketing.draft.generate.own' AND domain='marketing'
       AND operation='draft.generate.own' AND active=1)=1
    AND EXISTS (SELECT 1 FROM bk_auth.auth_authorization_migration
                WHERE migration_id='20261230_studio_v3_marketing_generation_permission'),
    1, 0);
