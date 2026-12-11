SELECT IF(
    (SELECT COUNT(*) FROM information_schema.columns
     WHERE table_schema=DATABASE() AND table_name='marketing_trade_image_group_confirmation')=12
    AND (SELECT COUNT(*) FROM information_schema.table_constraints
         WHERE constraint_schema=DATABASE() AND table_name='marketing_trade_image_group_confirmation'
           AND constraint_name IN ('PRIMARY','uq_trade_group_confirmation_request','uq_trade_group_confirmation_submission',
                                   'fk_trade_group_confirmation_submission','fk_trade_group_confirmation_group',
                                   'fk_trade_group_confirmation_revision','fk_trade_group_confirmation_owner'))=7,
    1,0);
