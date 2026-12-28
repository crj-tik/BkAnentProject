INSERT INTO user_account (username, password_hash, display_name, role_code, tenant_code, account_status, deleted)
VALUES ('broker01', '$2a$10$ZmOp25bIZbbJLus780rqTuVZff7jjdcmJ4VqhXgio/t073Q3b5AXC', 'Broker Demo', 'BROKER', 'local-demo', 'ACTIVE', 0);

INSERT INTO auth_role (role_code, role_name, description, active, assignable, deleted)
VALUES ('ADMIN', '系统管理员', '维护用户、角色和系统账户', 1, 1, 0);
INSERT INTO auth_role (role_code, role_name, description, active, assignable, deleted)
VALUES ('MANAGER', '门店经理', '查看门店经营数据并管理业务协作', 1, 1, 0);
INSERT INTO auth_role (role_code, role_name, description, active, assignable, deleted)
VALUES ('BROKER', '经纪人', '处理房源、客户和智能助手任务', 1, 1, 0);

INSERT INTO user_account (username, password_hash, display_name, role_code, tenant_code, account_status, deleted)
VALUES ('admin01', '$2a$10$ZmOp25bIZbbJLus780rqTuVZff7jjdcmJ4VqhXgio/t073Q3b5AXC', '系统管理员', 'ADMIN', 'local-demo', 'ACTIVE', 0);

-- Trusted local fixture mapping only; never infer admin from role_code in runtime writes.
UPDATE user_account SET business_admin=1 WHERE username='admin01';
INSERT INTO auth_user_authorization_state(user_id,status) SELECT id,'ACTIVE' FROM user_account;
INSERT INTO auth_user_role(user_id,role_id,active)
SELECT u.id,r.id,1 FROM user_account u JOIN auth_role r ON r.role_code=u.role_code;
INSERT INTO auth_permission(permission_code,domain,operation) VALUES
('agent.chat.use','agent','chat.use'),
('agent.workflow.read','agent','workflow.read'),
('agent.workflow.artifact.read','agent','workflow.artifact.read'),
('agent.workflow.invoke.platform-operations.analytics','agent','workflow.invoke.platform-operations.analytics'),
('agent.workflow.invoke.platform-operations.review','agent','workflow.invoke.platform-operations.review'),
('agent.workflow.invoke.platform-operations.knowledge','agent','workflow.invoke.platform-operations.knowledge'),
('auth.users.manage','auth','users.manage'),('auth.roles.manage','auth','roles.manage'),
('auth.business-identity.manage','auth','business-identity.manage'),
('interview.read','interview','read'),('interview.respond','interview','respond'),
('listing.read','listing','read'),('memory.read','memory','read'),
('business.kpi.read.all','business','kpi.read.all'),
('business.workload.read.all','business','workload.read.all'),
('business.assessment.calculate.all','business','assessment.calculate.all'),
('business.ranking.read.all','business','ranking.read.all'),
('business.ranking.rebuild.all','business','ranking.rebuild.all'),
('business.turnover.read.all','business','turnover.read.all'),
('business.store-dashboard.read.all','business','store-dashboard.read.all'),
('business.dashboard.read.all','business','dashboard.read.all'),
('business.review.action.feedback.store','business','review.action.feedback.store'),
('business.review.create.store','business','review.create.store'),
('business.review.observation.read.store','business','review.observation.read.store'),
('business.review.plan.confirm.store','business','review.plan.confirm.store'),
('business.review.plan.write.store','business','review.plan.write.store'),
('business.review.read.store','business','review.read.store'),
('knowledge.case.create.own','knowledge','case.create.own'),
('knowledge.case.edit.own','knowledge','case.edit.own'),
('knowledge.case.submit.own','knowledge','case.submit.own'),
('knowledge.case.generate.own','knowledge','case.generate.own'),
('knowledge.case.review.decide.own','knowledge','case.review.decide.own'),
('knowledge.case.review.decide.store','knowledge','case.review.decide.store'),
('knowledge.case.publish.own','knowledge','case.publish.own'),
('knowledge.case.publish.store','knowledge','case.publish.store'),
('knowledge.case.withdraw.own','knowledge','case.withdraw.own'),
('knowledge.case.withdraw.store','knowledge','case.withdraw.store'),
('knowledge.case.read.own','knowledge','case.read.own'),
('knowledge.case.read.store','knowledge','case.read.store'),
('marketing.campaign.publish.manage','marketing','campaign.publish.manage'),
('marketing.campaign.channel.bind','marketing','campaign.channel.bind'),
('marketing.campaign.rights.review','marketing','campaign.rights.review');
-- 本地受控种子与受管迁移使用同一角色分配，但不更改任何用户身份。
INSERT INTO auth_permission(permission_code,domain,operation) VALUES
('listing.create','listing','create'),
('listing.update.own','listing','update.own'),
('customer.read','customer','read'),
('customer.create','customer','create'),
('customer.update.own','customer','update.own'),
('customer.follow.read.own','customer','follow.read.own'),
('customer.follow.write.own','customer','follow.write.own'),
('customer.favorite.read.own','customer','favorite.read.own'),
('customer.favorite.write.own','customer','favorite.write.own'),
('customer.match.own','customer','match.own'),
('compare.report.create','listing','comparison.report.create'),
('compare.report.read.own','listing','comparison.report.read.own'),
('media.task.read.own','media','task.read.own'),
('notification.message.read.own','notification','message.read.own'),
('notification.message.mark-read.own','notification','message.mark-read.own'),
('interview.initiate','interview','initiate'),
('interview.end','interview','end'),
('memory.write','memory','write'),
('memory.search','memory','search');
INSERT INTO auth_role_permission(role_id,permission_code)
SELECT r.id,p.permission_code FROM auth_role r CROSS JOIN auth_permission p
WHERE (r.role_code='BROKER' AND p.permission_code IN (
'agent.chat.use',
'agent.workflow.read',
'agent.workflow.artifact.read',
'listing.read',
'listing.create',
'listing.update.own',
'customer.read',
'customer.create',
'customer.update.own',
'customer.follow.read.own',
'customer.follow.write.own',
'customer.favorite.read.own',
'customer.favorite.write.own',
'customer.match.own',
'compare.report.create',
'compare.report.read.own',
'media.task.read.own',
'notification.message.read.own',
'notification.message.mark-read.own',
'interview.initiate',
'interview.read',
'interview.respond',
'interview.end',
'memory.read',
'memory.write',
'memory.search')) OR (r.role_code='MANAGER' AND p.permission_code IN (
'agent.chat.use',
'agent.workflow.read',
'agent.workflow.artifact.read',
'notification.message.read.own',
'notification.message.mark-read.own'));


-- 2026-12-28 复盘：显式角色配置；个人行动不可由旧全店反馈权限代办。
INSERT INTO auth_permission(permission_code,domain,operation) VALUES
('business.review.action.read.own','business','review.action.read.own'),
('business.review.action.feedback.own','business','review.action.feedback.own'),
('business.review.experience.read','business','review.experience.read'),
('business.review.experience.feedback.own','business','review.experience.feedback.own'),
('business.review.experience.governance.review','business','review.experience.governance.review');
UPDATE auth_permission SET active=0,version=version+1 WHERE permission_code='business.review.action.feedback.store';
INSERT INTO auth_role_permission(role_id,permission_code)
SELECT r.id,p.permission_code FROM auth_role r CROSS JOIN auth_permission p
WHERE (r.role_code IN ('BROKER','MANAGER') AND p.permission_code IN ('business.review.action.read.own','business.review.action.feedback.own'))
   OR (r.role_code='MANAGER' AND p.permission_code IN ('business.review.create.store','business.review.read.store',
       'business.review.plan.write.store','business.review.plan.confirm.store','business.review.observation.read.store'))
   OR (r.role_code IN ('BROKER','MANAGER','ADMIN','PLATFORM_ADMIN')
       AND p.permission_code IN ('business.review.experience.read','business.review.experience.feedback.own'));
