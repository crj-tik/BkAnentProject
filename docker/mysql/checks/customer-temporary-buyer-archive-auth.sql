SELECT IF(
    EXISTS (SELECT 1 FROM auth_permission WHERE permission_code='customer.temporary-buyer.archive.identity' AND active=1)
    AND EXISTS (SELECT 1 FROM auth_authorization_migration WHERE migration_id='20261209_customer_temporary_buyer_archive_auth'), 1, 0);
