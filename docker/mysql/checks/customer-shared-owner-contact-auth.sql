SELECT IF(
 (SELECT COUNT(*) FROM auth_permission WHERE active=1 AND domain='customer' AND permission_code IN
 ('customer.owner.contact.update.own','customer.owner.contact.update.all') AND version>=1)=2
 AND EXISTS(SELECT 1 FROM auth_authorization_migration WHERE migration_id='20261225_customer_shared_owner_contact_auth'),1,0);
