SELECT
    (SELECT COUNT(*) FROM information_schema.columns
     WHERE table_schema=DATABASE() AND table_name='marketing_publication_original_authority'
       AND column_name IN ('work_uuid','company_id','original_user_id','current_holder_user_id',
           'authority_version','batch_id','item_id','original_hash','verified_at_ms')) = 9
    AND
    (SELECT COUNT(*) FROM information_schema.columns
     WHERE table_schema=DATABASE() AND table_name='marketing_publication_work_grant_proof'
       AND column_name IN ('grant_id','company_id','granted_by_user_id','request_uuid','grant_authority_version',
           'grant_source_ref','revoked_by_user_id','revoked_at_ms','revoke_authority_version','revoke_source_ref')) = 10
    AND
    (SELECT COUNT(*) FROM information_schema.table_constraints WHERE table_schema=DATABASE() AND enforced='YES'
       AND ((table_name='marketing_publication_original_authority'
           AND constraint_name IN ('PRIMARY','fk_mpoa_original','ck_mpoa_subject'))
         OR (table_name='marketing_publication_work_grant_proof'
           AND constraint_name IN ('PRIMARY','uk_mpwgp_request','fk_mpwgp_grant','ck_mpwgp_revoke')))) = 7 AS migration_ok;
