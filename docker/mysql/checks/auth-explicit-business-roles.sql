SELECT IF(
    EXISTS (SELECT 1 FROM auth_authorization_migration WHERE migration_id='20261228_explicit_business_roles')
    AND (SELECT COUNT(*) FROM auth_role r JOIN auth_role_permission rp ON rp.role_id=r.id
         JOIN auth_permission p ON p.permission_code=rp.permission_code
         WHERE BINARY r.role_code='BROKER' AND r.active=1 AND r.deleted=0 AND p.active=1
         AND p.permission_code IN ('agent.chat.use',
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
             'memory.search'))=26
    AND (SELECT COUNT(*) FROM auth_role r JOIN auth_role_permission rp ON rp.role_id=r.id
         JOIN auth_permission p ON p.permission_code=rp.permission_code
         WHERE BINARY r.role_code='MANAGER' AND r.active=1 AND r.deleted=0 AND p.active=1
         AND p.permission_code IN ('agent.chat.use',
             'agent.workflow.read',
             'agent.workflow.artifact.read',
             'notification.message.read.own',
             'notification.message.mark-read.own'))=5,1,0);
