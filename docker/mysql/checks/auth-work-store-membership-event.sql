SELECT (
    (SELECT COUNT(*) FROM information_schema.columns
     WHERE table_schema=DATABASE() AND table_name='auth_work_store_membership_event'
       AND column_name IN ('membership_id','event_slot','action_code','user_id','company_id','store_org_id',
           'store_business_id','store_org_revision','valid_from','planned_until','event_at','operator_user_id','auth_event_id'))=13
    AND (SELECT COUNT(*) FROM information_schema.table_constraints
     WHERE table_schema=DATABASE() AND table_name='auth_work_store_membership_event'
       AND constraint_name IN ('PRIMARY','fk_auth_work_store_membership','chk_auth_work_store_identity',
           'chk_auth_work_store_times','chk_auth_work_store_actions'))=5
);
