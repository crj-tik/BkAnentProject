SELECT IF(
 (SELECT COUNT(*) FROM auth_permission WHERE domain='business' AND active=1 AND permission_code IN
 ('business.review.experience.read','business.review.experience.feedback.own','business.review.experience.governance.review'))=3
 AND EXISTS(SELECT 1 FROM auth_authorization_migration WHERE migration_id='20261228_review_experience_authorization'),1,0);
