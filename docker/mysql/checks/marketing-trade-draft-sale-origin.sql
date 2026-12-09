SELECT IF(
    (SELECT COUNT(*) FROM information_schema.columns
     WHERE table_schema=DATABASE() AND table_name='marketing_trade_draft_sale_origin')=5
    AND (SELECT COUNT(*) FROM information_schema.table_constraints
         WHERE constraint_schema=DATABASE() AND table_name='marketing_trade_draft_sale_origin'
           AND constraint_name IN ('PRIMARY','fk_trade_sale_origin_draft','fk_trade_sale_origin_revision'))=3,
    1,0);
