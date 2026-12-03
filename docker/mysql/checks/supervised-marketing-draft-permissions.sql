SELECT IF(
    (SELECT COUNT(*) FROM bk_auth.auth_permission
     WHERE active=1 AND domain='marketing'
       AND operation IN ('draft.write.own','draft.review.own')
       AND permission_code=CONCAT('marketing.',operation))=2
    AND EXISTS (SELECT 1 FROM bk_auth.auth_authorization_migration
                WHERE migration_id='20261203_supervised_marketing_draft_permissions'),
    1, 0);
