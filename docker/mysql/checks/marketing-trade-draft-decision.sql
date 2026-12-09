SELECT IF(
    (SELECT COUNT(*) FROM information_schema.columns
     WHERE table_schema=DATABASE() AND table_name='marketing_trade_draft_decision')=8
    AND (SELECT COUNT(*) FROM information_schema.table_constraints
         WHERE constraint_schema=DATABASE() AND table_name='marketing_trade_draft_decision'
           AND constraint_name IN ('PRIMARY','uq_trade_decision_review','uq_trade_decision_request',
                                   'fk_trade_decision_review','ck_trade_decision_outcome'))=5,
    1,0);
