SELECT IF(
    (SELECT COUNT(*) FROM auth_permission WHERE permission_code IN ('customer.identity.read.own','customer.identity.attest.own')
      AND domain='customer' AND active=1)=2
    AND EXISTS (SELECT 1 FROM auth_authorization_migration WHERE migration_id='20261209_customer_identity_authorization'),1,0);
