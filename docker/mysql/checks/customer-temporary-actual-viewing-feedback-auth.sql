SELECT IF(
    EXISTS (SELECT 1 FROM auth_permission WHERE permission_code='customer.viewing.feedback.confirm.temporary.own' AND active=1)
    AND EXISTS (SELECT 1 FROM auth_authorization_migration WHERE migration_id='20261210_customer_temporary_actual_viewing_feedback_auth'), 1, 0);
