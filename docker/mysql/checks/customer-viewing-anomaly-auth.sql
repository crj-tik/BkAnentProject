SELECT IF(
 (SELECT COUNT(*) FROM auth_permission WHERE permission_code='customer.viewing.anomaly.read.exact'
  AND domain='customer' AND operation='viewing.anomaly.read.exact' AND active=1)=1
 AND EXISTS(SELECT 1 FROM auth_authorization_migration WHERE migration_id='20261228_customer_viewing_anomaly_authorization'),1,0);
