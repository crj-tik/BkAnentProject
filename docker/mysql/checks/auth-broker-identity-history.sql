SELECT IF((SELECT COUNT(*) FROM information_schema.columns
    WHERE table_schema='bk_auth' AND table_name='auth_broker_identity_history'
      AND column_name IN ('event_id','subject_user_id','subject_company_id','operator_user_id','operator_revision',
        'action_code','broker_before','broker_after','revision_before','revision_after','effective_at'))=11
    AND (SELECT COUNT(*) FROM information_schema.statistics
        WHERE table_schema='bk_auth' AND table_name='auth_broker_identity_history'
          AND index_name='uk_auth_broker_history_subject_revision' AND non_unique=0)=2,1,0);
