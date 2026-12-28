SELECT IF(
 (SELECT COUNT(*) FROM auth_permission WHERE domain='business' AND active=1 AND permission_code IN
 ('business.review.create.store','business.review.read.store','business.review.plan.write.store','business.review.plan.confirm.store',
  'business.review.observation.read.store','business.review.action.read.own','business.review.action.feedback.own'))=7
 AND EXISTS(SELECT 1 FROM auth_permission WHERE permission_code='business.review.action.feedback.store' AND active=0)
 AND NOT EXISTS(SELECT 1 FROM auth_role_permission WHERE permission_code='business.review.action.feedback.store')
 AND EXISTS(SELECT 1 FROM auth_authorization_migration WHERE migration_id='20261228_review_action_authorization'),1,0);
