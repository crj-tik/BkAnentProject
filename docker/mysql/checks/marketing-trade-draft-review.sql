SELECT IF(
    (SELECT COUNT(*) FROM information_schema.columns
     WHERE table_schema=DATABASE() AND table_name='marketing_trade_draft_review')=15
    AND (SELECT COUNT(*) FROM information_schema.table_constraints
         WHERE constraint_schema=DATABASE() AND table_name='marketing_trade_draft_review'
           AND constraint_name IN ('PRIMARY','uq_trade_review_revision','uq_trade_review_request',
                                   'fk_trade_review_revision','fk_trade_review_owner'))=5,
    1,0);
