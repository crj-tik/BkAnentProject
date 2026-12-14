SELECT
    (SELECT COUNT(*) FROM information_schema.columns
     WHERE table_schema=DATABASE() AND table_name='marketing_publication_work_grant'
       AND column_name IN ('grant_id','grant_version','company_id','approver_user_id','grantee_user_id',
           'work_uuid','channel','granted_at_ms','valid_from_ms','expires_at_ms','purpose_note','revoked_at_ms')) = 12
    AND
    (SELECT COUNT(*) FROM information_schema.table_constraints
     WHERE table_schema=DATABASE() AND table_name='marketing_publication_work_grant' AND enforced='YES'
       AND constraint_name IN ('PRIMARY','ck_mpw_grant_scope','ck_mpw_grant_time')) = 3 AS migration_ok;
