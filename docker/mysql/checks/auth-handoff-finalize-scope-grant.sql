SELECT (
    (SELECT COUNT(*) FROM information_schema.table_constraints WHERE table_schema=DATABASE()
        AND table_name='auth_handoff_finalize_scope_request' AND constraint_name IN
           ('PRIMARY','uk_handoff_scope_config_command','uk_handoff_scope_review_command','chk_handoff_scope_request'))=4
    AND (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE()
        AND table_name='auth_handoff_finalize_scope_grant' AND column_name IN
        ('grant_id','grant_version','reviewer_user_id','company_id','department_id','store_org_id','store_business_id',
         'store_org_revision','operation_code','configured_by','configure_event_id','valid_from','valid_until','revoked_at','request_id','reviewed_by','review_event_id'))=17
    AND (SELECT COUNT(*) FROM information_schema.table_constraints WHERE table_schema=DATABASE()
        AND table_name='auth_handoff_finalize_scope_grant' AND constraint_name IN
        ('PRIMARY','uk_handoff_finalize_scope','fk_handoff_scope_reviewer','fk_handoff_scope_configurator',
         'fk_handoff_scope_request','fk_handoff_scope_company','fk_handoff_scope_department','fk_handoff_scope_store','chk_handoff_scope_exact'))=9
);
