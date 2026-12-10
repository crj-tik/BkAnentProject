SELECT IF(
    (SELECT COUNT(*) FROM information_schema.columns
     WHERE table_schema=DATABASE() AND table_name='marketing_trade_image_internal_confirmation')=7
    AND (SELECT COUNT(*) FROM information_schema.table_constraints
         WHERE constraint_schema=DATABASE() AND table_name='marketing_trade_image_internal_confirmation'
           AND constraint_name IN ('PRIMARY','uq_trade_image_internal_packet','uq_trade_image_internal_request',
                                   'fk_trade_image_internal_packet'))=4,
    1,0);
