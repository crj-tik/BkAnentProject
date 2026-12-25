SELECT IF(
 (SELECT COUNT(*) FROM auth_permission WHERE active=1 AND domain='customer' AND permission_code='customer.buyer.project.transfer' AND version>=1)=1
 AND EXISTS(SELECT 1 FROM auth_authorization_migration WHERE migration_id='20261225_customer_buyer_project_transfer_auth'),1,0);
