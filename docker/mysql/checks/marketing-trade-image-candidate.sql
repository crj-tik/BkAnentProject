SELECT IF(
    (SELECT COUNT(*) FROM information_schema.columns
     WHERE table_schema=DATABASE() AND table_name='marketing_trade_image_candidate')=14
    AND (SELECT COUNT(*) FROM information_schema.table_constraints
         WHERE constraint_schema=DATABASE() AND table_name='marketing_trade_image_candidate'
           AND constraint_name IN ('PRIMARY','uq_trade_image_candidate_request','uq_trade_image_candidate_version',
                                   'fk_trade_image_candidate_revision','fk_trade_image_candidate_owner',
                                   'fk_trade_image_candidate_image'))=6,
    1,0);
