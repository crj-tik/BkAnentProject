SELECT IF(
    EXISTS (SELECT 1 FROM auth_permission WHERE permission_code='customer.signing.identity.own' AND domain='customer' AND active=1)
    AND EXISTS (SELECT 1 FROM auth_authorization_migration WHERE migration_id='20261209_customer_signing_identity_authorization'),1,0);
