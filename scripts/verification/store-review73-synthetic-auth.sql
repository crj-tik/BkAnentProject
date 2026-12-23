-- 仅在本地隔离迁移后的 bk_auth 执行。运行前从一次性口令文件生成 bcrypt，按参数绑定 @review73_bcrypt。
-- 不使用真实账号或 ON DUPLICATE UPDATE。启动器必须先确认受管 PLATFORM_ADMIN 尚无人绑定。
START TRANSACTION;
SELECT id INTO @review73_admin_role FROM auth_role
 WHERE role_code='PLATFORM_ADMIN' AND role_type='MANAGEMENT' AND active=1 AND deleted=0 AND assignable=0 FOR UPDATE;
-- 本轮临时库中，复用受管角色并只保留运行所需的最小已有管理点，不给合成管理员任何复盘权限。
DELETE FROM auth_role_permission WHERE role_id=@review73_admin_role AND permission_code<>'auth.users.manage';
INSERT INTO auth_role(id,role_code,role_name) VALUES
(87007301,'PILOT_REVIEW73_MGR','合成复盘经理'),(87007302,'PILOT_REVIEW73_READ','合成复盘只读');
INSERT INTO auth_role_permission(role_id,permission_code)
 SELECT 87007301,permission_code FROM auth_permission WHERE active=1 AND permission_code IN
 ('business.review.create.store','business.review.read.store','business.review.plan.write.store','business.review.plan.confirm.store','business.review.observation.read.store');
INSERT INTO auth_role_permission(role_id,permission_code)
 SELECT 87007302,permission_code FROM auth_permission WHERE active=1 AND permission_code='business.review.read.store';
INSERT INTO user_account(id,username,password_hash,display_name,role_code,tenant_code,business_admin) VALUES
(87007301,'review73-manager',@review73_bcrypt,'合成复盘经理','PILOT_REVIEW73_MGR','review73fixture',0),
(87007302,'review73-reader',@review73_bcrypt,'合成复盘只读','PILOT_REVIEW73_READ','review73fixture',0),
(87007303,'review73-foreign',@review73_bcrypt,'合成其他门店经理','PILOT_REVIEW73_MGR','review73fixture',0),
(87007304,'review73-admin',@review73_bcrypt,'合成无门店账号管理员','PLATFORM_ADMIN','review73fixture',0);
INSERT INTO auth_user_authorization_state(user_id,status) VALUES
(87007301,'ACTIVE'),(87007302,'ACTIVE'),(87007303,'ACTIVE'),(87007304,'ACTIVE');
INSERT INTO auth_user_role(user_id,role_id) VALUES
(87007301,87007301),(87007302,87007302),(87007303,87007301),(87007304,@review73_admin_role);
INSERT INTO auth_org_unit(id,org_code,org_name,org_type,parent_id,store_business_id) VALUES
(87007300,'PILOT_REVIEW73_CO','合成独立演习公司','COMPANY',NULL,NULL);
INSERT INTO auth_org_unit(id,org_code,org_name,org_type,parent_id,store_business_id) VALUES
(87007301,'PILOT_REVIEW73_A','合成门店 A','STORE',87007300,87007301),
(87007302,'PILOT_REVIEW73_B','合成门店 B','STORE',87007300,87007302);
INSERT INTO auth_org_membership(user_id,org_id,is_primary) VALUES
(87007301,87007301,1),(87007302,87007301,1),(87007303,87007302,1),(87007304,87007300,1);
-- 模拟已经完成独立迁移的落账状态，不放宽正常 Auth 的启动验证。
UPDATE auth_authorization_policy SET role_only_mode=1 WHERE policy_id=1 AND role_only_mode=0;
COMMIT;
SELECT u.user_id,GROUP_CONCAT(p.permission_code ORDER BY p.permission_code SEPARATOR ',')
 FROM auth_user_role u JOIN auth_role r ON r.id=u.role_id
 JOIN auth_role_permission rp ON rp.role_id=r.id JOIN auth_permission p ON p.permission_code=rp.permission_code
 WHERE u.user_id BETWEEN 87007301 AND 87007304 AND u.active=1 AND r.active=1 AND r.deleted=0 AND p.active=1
   AND u.valid_from IS NULL AND u.valid_until IS NULL
 GROUP BY u.user_id ORDER BY u.user_id;
