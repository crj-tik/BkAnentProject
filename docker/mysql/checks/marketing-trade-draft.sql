SELECT IF(
    (SELECT COUNT(*) FROM information_schema.columns
     WHERE table_schema=DATABASE() AND table_name='marketing_trade_draft')=6
    AND (SELECT COUNT(*) FROM information_schema.columns
         WHERE table_schema=DATABASE() AND table_name='marketing_trade_draft_revision')=14
    AND (SELECT COUNT(*) FROM information_schema.table_constraints
         WHERE constraint_schema=DATABASE() AND table_name='marketing_trade_draft_revision'
           AND constraint_name IN ('PRIMARY','uq_marketing_trade_draft_request','fk_marketing_trade_draft_revision'))=3,
    1,0);
