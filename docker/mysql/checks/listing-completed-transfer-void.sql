SELECT IF(
    (SELECT COUNT(*) FROM information_schema.columns
     WHERE table_schema=DATABASE() AND table_name='listing_transfer_void_request')=8
    AND (SELECT COUNT(*) FROM information_schema.columns
         WHERE table_schema=DATABASE() AND table_name='listing_transfer_void_confirmation')=11
    AND (SELECT COUNT(*) FROM information_schema.table_constraints
         WHERE constraint_schema=DATABASE() AND table_name='listing_transfer_void_request'
           AND constraint_name IN ('uq_void_request_completion','uq_void_initiator_key','uq_void_proposal_binding','fk_void_request_completion'))=4
    AND (SELECT COUNT(*) FROM information_schema.table_constraints
         WHERE constraint_schema=DATABASE() AND table_name='listing_transfer_void_confirmation'
           AND constraint_name IN ('uq_void_confirm_proposal','uq_void_confirm_completion','uq_void_reviewer_key','fk_void_exact_proposal','chk_void_distinct_actors'))=5,
    1,0);
