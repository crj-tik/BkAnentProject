SELECT IF(
    (SELECT COUNT(*) FROM bk_auth.auth_permission
     WHERE active=1 AND domain='marketing'
       AND operation IN ('campaign.publish.manage','campaign.channel.bind','campaign.rights.review')
       AND permission_code=CONCAT('marketing.',operation))=3
    AND EXISTS (SELECT 1 FROM bk_auth.auth_authorization_migration
                WHERE migration_id='20261204_marketing_department_authority'),
    1, 0);
