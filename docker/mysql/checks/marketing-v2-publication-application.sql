SELECT
    (SELECT COUNT(*) FROM information_schema.columns
     WHERE table_schema=DATABASE() AND table_name='marketing_v2_publication_application'
       AND column_name IN ('application_id','company_id','applicant_user_id','request_key','request_fingerprint',
           'state','checked_at_ms','outcome_json')) = 8
    AND
    (SELECT COUNT(*) FROM information_schema.table_constraints
     WHERE table_schema=DATABASE() AND table_name='marketing_v2_publication_application' AND enforced='YES'
       AND constraint_name IN ('PRIMARY','uq_mvpa_request','ck_mvpa_evidence')) = 3 AS migration_ok;
