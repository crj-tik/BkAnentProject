SELECT EXISTS (SELECT 1 FROM information_schema.check_constraints
    WHERE constraint_schema=DATABASE() AND constraint_name='ck_marketing_right_loss_disposition'
      AND check_clause LIKE '%NOTICE_COMPLETED%' AND check_clause LIKE '%station:%');
