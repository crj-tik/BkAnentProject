-- 本轮 fresh Auth 库内：只使用已登记的经营分析权限点，不改原角色或生产权限。
START TRANSACTION;
INSERT INTO auth_role(id,role_code,role_name) VALUES
 (87007201,'PILOT_REVIEW72_ANALYST','合成分析及重建'),
 (87007202,'PILOT_REVIEW72_READ','合成分析只读'),
 (87007203,'PILOT_REVIEW72_PARTIAL','合成大屏缺少流转权限');
INSERT INTO auth_role_permission(role_id,permission_code)
SELECT 87007201, permission_code FROM auth_permission WHERE active=1 AND permission_code IN (
 'business.kpi.read.all','business.workload.read.all','business.assessment.calculate.all','business.ranking.read.all',
 'business.ranking.rebuild.all','business.turnover.read.all','business.store-dashboard.read.all','business.dashboard.read.all');
INSERT INTO auth_role_permission(role_id,permission_code)
SELECT 87007202, permission_code FROM auth_role_permission WHERE role_id=87007201 AND permission_code<>'business.ranking.rebuild.all';
INSERT INTO auth_role_permission(role_id,permission_code)
SELECT 87007203, permission_code FROM auth_role_permission WHERE role_id=87007202 AND permission_code<>'business.turnover.read.all';
INSERT INTO user_account(id,username,password_hash,display_name,role_code,tenant_code,business_admin) VALUES
 (87007201,'review72-analyst',@review73_bcrypt,'合成分析复盘','PILOT_REVIEW72_ANALYST','review73fixture',0),
 (87007202,'review72-read',@review73_bcrypt,'合成分析只读','PILOT_REVIEW72_READ','review73fixture',0),
 (87007203,'review72-partial',@review73_bcrypt,'合成大屏缺权','PILOT_REVIEW72_PARTIAL','review73fixture',0);
INSERT INTO auth_user_authorization_state(user_id,status) VALUES (87007201,'ACTIVE'),(87007202,'ACTIVE'),(87007203,'ACTIVE');
INSERT INTO auth_user_role(user_id,role_id) VALUES
 (87007201,87007201),(87007202,87007202),(87007203,87007203),(87007201,87007301);
INSERT INTO auth_org_membership(user_id,org_id,is_primary) VALUES
 (87007201,87007301,1),(87007202,87007301,1),(87007203,87007301,1);
COMMIT;
SELECT CONCAT_WS(':',
 (SELECT COUNT(*) FROM auth_role_permission WHERE role_id=87007201),
 (SELECT COUNT(*) FROM auth_role_permission WHERE role_id=87007202),
 (SELECT COUNT(*) FROM auth_role_permission WHERE role_id=87007203),
 (SELECT COUNT(*) FROM auth_user_role WHERE user_id=87007201),
 (SELECT COUNT(*) FROM auth_user_role WHERE user_id IN (87007202,87007203) AND role_id=87007301));
