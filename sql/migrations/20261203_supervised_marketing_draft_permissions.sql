-- Register the two supervised draft permissions without assigning any role or user.
USE bk_auth;
START TRANSACTION;
SELECT lock_id FROM auth_authorization_writer_lock WHERE lock_id=1 FOR UPDATE;

SET @supervised_marketing_draft_catalog = NOT EXISTS (
    SELECT 1 FROM auth_authorization_migration
    WHERE migration_id='20261203_supervised_marketing_draft_permissions'
);

INSERT IGNORE INTO auth_permission (permission_code, domain, operation, active, version)
SELECT CONCAT('marketing.', p.operation), 'marketing', p.operation, 1, 1 FROM (
    SELECT 'draft.write.own' operation
    UNION ALL SELECT 'draft.review.own'
) p WHERE @supervised_marketing_draft_catalog;

-- Refresh the signed permission facts, including the legacy catalog-based administrator snapshot.
UPDATE auth_user_authorization_state
SET permission_revision=permission_revision+1, updated_at=CURRENT_TIMESTAMP(6)
WHERE @supervised_marketing_draft_catalog;

INSERT INTO auth_authorization_outbox (event_id, affected_users, revisions, reason)
SELECT CONCAT('supervised-draft-catalog-20261203-', s.user_id), CONCAT('[',s.user_id,']'),
       JSON_ARRAY(JSON_OBJECT('userId',s.user_id,'permissionRevision',s.permission_revision,
                              'credentialEpoch',s.credential_epoch,'status',s.status)), 'CATALOG_CHANGE'
FROM auth_user_authorization_state s WHERE @supervised_marketing_draft_catalog;

INSERT INTO auth_authorization_migration (migration_id)
SELECT '20261203_supervised_marketing_draft_permissions' WHERE @supervised_marketing_draft_catalog;
COMMIT;
