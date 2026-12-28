-- KI-296：只恢复批准的角色授权；不按用户、岗位或管理员标志回填。
USE bk_auth;
CREATE TEMPORARY TABLE ki296_catalog (
    code VARCHAR(160) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    domain_name VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    op VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    manager_enabled TINYINT NOT NULL
);
INSERT INTO ki296_catalog(code,domain_name,op,manager_enabled) VALUES
('agent.chat.use','agent','chat.use',1),
('agent.workflow.read','agent','workflow.read',1),
('agent.workflow.artifact.read','agent','workflow.artifact.read',1),
('listing.read','listing','read',0),
('listing.create','listing','create',0),
('listing.update.own','listing','update.own',0),
('customer.read','customer','read',0),
('customer.create','customer','create',0),
('customer.update.own','customer','update.own',0),
('customer.follow.read.own','customer','follow.read.own',0),
('customer.follow.write.own','customer','follow.write.own',0),
('customer.favorite.read.own','customer','favorite.read.own',0),
('customer.favorite.write.own','customer','favorite.write.own',0),
('customer.match.own','customer','match.own',0),
('compare.report.create','listing','comparison.report.create',0),
('compare.report.read.own','listing','comparison.report.read.own',0),
('media.task.read.own','media','task.read.own',0),
('notification.message.read.own','notification','message.read.own',1),
('notification.message.mark-read.own','notification','message.mark-read.own',1),
('interview.initiate','interview','initiate',0),
('interview.read','interview','read',0),
('interview.respond','interview','respond',0),
('interview.end','interview','end',0),
('memory.read','memory','read',0),
('memory.write','memory','write',0),
('memory.search','memory','search',0);
START TRANSACTION;
SELECT lock_id FROM auth_authorization_writer_lock WHERE lock_id=1 FOR UPDATE;
SET @ki296_ready=(SELECT COUNT(*)=1 FROM auth_authorization_writer_lock WHERE lock_id=1)
    AND EXISTS (SELECT 1 FROM auth_authorization_migration WHERE migration_id='20261028_baseline_permission_retirement')
    AND NOT EXISTS (SELECT 1 FROM auth_authorization_migration WHERE migration_id='20261228_explicit_business_roles');
-- 目录必须与历史真源完全一致，不新造角色、代码或授权身份。
SET @ki296_ready=@ki296_ready AND (SELECT COUNT(*)=26 FROM auth_permission p JOIN ki296_catalog k
    ON k.code=p.permission_code AND k.domain_name=p.domain AND k.op=p.operation);
SET @ki296_ready=@ki296_ready AND (SELECT COUNT(*)=2 FROM auth_role
    WHERE BINARY role_code IN ('BROKER','MANAGER') AND active=1 AND deleted=0);
-- 启用目录不能复活未批准的休眠授权；发现冲突则整单不写，保留动态角色现有有效配置。
SET @ki296_ready=@ki296_ready AND NOT EXISTS (
    SELECT 1 FROM auth_role_permission rp JOIN auth_permission p ON p.permission_code=rp.permission_code
    JOIN ki296_catalog k ON k.code=p.permission_code LEFT JOIN auth_role r ON r.id=rp.role_id
    WHERE p.active=0 AND (r.id IS NULL OR NOT (BINARY r.role_code='BROKER' OR (BINARY r.role_code='MANAGER' AND k.manager_enabled=1)))
);
UPDATE auth_permission p SET p.active=1,p.version=p.version+1 WHERE @ki296_ready AND p.active=0
  AND EXISTS (SELECT 1 FROM ki296_catalog k WHERE k.code=p.permission_code);
INSERT INTO auth_role_permission(role_id,permission_code)
SELECT r.id,k.code FROM auth_role r CROSS JOIN ki296_catalog k
WHERE @ki296_ready AND r.active=1 AND r.deleted=0
  AND (BINARY r.role_code='BROKER' OR (BINARY r.role_code='MANAGER' AND k.manager_enabled=1))
  AND NOT EXISTS (SELECT 1 FROM auth_role_permission old WHERE old.role_id=r.id AND old.permission_code=k.code);
-- 旧快照可能向零权限用户附带基础业务动作，需给全体状态发新版并让消费者重验。
UPDATE auth_user_authorization_state SET permission_revision=permission_revision+1,
    updated_at=CURRENT_TIMESTAMP(6) WHERE @ki296_ready;
INSERT INTO auth_authorization_outbox(event_id,affected_users,revisions,reason)
SELECT CONCAT('ki296-explicit-',s.user_id),CONCAT('[',s.user_id,']'),
    JSON_ARRAY(JSON_OBJECT('userId',s.user_id,'permissionRevision',s.permission_revision,
        'credentialEpoch',s.credential_epoch,'status',s.status)),'CATALOG_CHANGE'
FROM auth_user_authorization_state s WHERE @ki296_ready;
INSERT INTO auth_authorization_migration(migration_id)
SELECT '20261228_explicit_business_roles' WHERE @ki296_ready;
COMMIT;
DROP TEMPORARY TABLE ki296_catalog;
