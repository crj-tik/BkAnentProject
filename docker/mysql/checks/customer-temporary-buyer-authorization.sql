SELECT IF(
    (SELECT COUNT(*) FROM auth_permission WHERE permission_code IN ('customer.temporary-buyer.read.own','customer.temporary-buyer.verify.own') AND active=1) = 2
    AND EXISTS (SELECT 1 FROM auth_authorization_migration WHERE migration_id='20261209_customer_temporary_buyer_authorization'), 1, 0);
