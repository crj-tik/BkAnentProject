-- Register explicit, unassigned operations and re-version signed Auth snapshots for the DEPARTMENT projection.
USE bk_auth;
START TRANSACTION;
SELECT lock_id FROM auth_authorization_writer_lock WHERE lock_id=1 FOR UPDATE;

SET @marketing_department_authority = NOT EXISTS (
    SELECT 1 FROM auth_authorization_migration WHERE migration_id='20261204_marketing_department_authority'
) AND NOT EXISTS (
    -- A pre-existing link could silently grant a newly registered operation; require explicit reconciliation.
    SELECT 1 FROM auth_role_permission WHERE permission_code IN (
        'marketing.campaign.publish.manage', 'marketing.campaign.channel.bind', 'marketing.campaign.rights.review')
) AND NOT EXISTS (
    SELECT 1 FROM auth_permission p JOIN (
        SELECT 'marketing.campaign.publish.manage' code, 'campaign.publish.manage' operation
        UNION ALL SELECT 'marketing.campaign.channel.bind', 'campaign.channel.bind'
        UNION ALL SELECT 'marketing.campaign.rights.review', 'campaign.rights.review'
    ) expected ON expected.code=p.permission_code
    WHERE p.active<>1 OR p.domain<>'marketing' OR p.operation<>expected.operation
);

INSERT IGNORE INTO auth_permission (permission_code, domain, operation, active, version)
SELECT CONCAT('marketing.', p.operation), 'marketing', p.operation, 1, 1 FROM (
    SELECT 'campaign.publish.manage' operation
    UNION ALL SELECT 'campaign.channel.bind'
    UNION ALL SELECT 'campaign.rights.review'
) p WHERE @marketing_department_authority;

-- Advance rather than republish a different identity/hash behind the Redis same-revision fence.
UPDATE auth_user_authorization_state
SET permission_revision=permission_revision+1, updated_at=CURRENT_TIMESTAMP(6)
WHERE @marketing_department_authority;

INSERT INTO auth_authorization_outbox (event_id, affected_users, revisions, reason)
SELECT CONCAT('marketing-dept-auth-20261204-', s.user_id), CONCAT('[',s.user_id,']'),
       JSON_ARRAY(JSON_OBJECT('userId',s.user_id,'permissionRevision',s.permission_revision,
                              'credentialEpoch',s.credential_epoch,'status',s.status)), 'CATALOG_CHANGE'
FROM auth_user_authorization_state s WHERE @marketing_department_authority;

INSERT INTO auth_authorization_migration (migration_id)
SELECT '20261204_marketing_department_authority' WHERE @marketing_department_authority;
COMMIT;
