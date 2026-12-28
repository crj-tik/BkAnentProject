SELECT IF(
 (SELECT COUNT(*) FROM auth_permission WHERE permission_code='customer.viewing.history.review'
  AND domain='customer' AND operation='viewing.history.review' AND active=1)=1
 AND EXISTS(SELECT 1 FROM auth_authorization_migration WHERE migration_id='20261228_customer_viewing_history_authorization'),1,0);
