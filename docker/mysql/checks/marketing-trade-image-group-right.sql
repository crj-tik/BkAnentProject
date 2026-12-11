SELECT IF(
    (SELECT COUNT(*) FROM information_schema.columns
     WHERE table_schema=DATABASE() AND table_name='marketing_trade_image_group_right')=12
    AND (SELECT COUNT(*) FROM information_schema.key_column_usage
         WHERE table_schema=DATABASE() AND table_name='marketing_trade_image_group_right'
           AND referenced_table_name='marketing_trade_image_group_confirmation'
           AND column_name='confirmation_id' AND referenced_column_name='confirmation_id')=1,
    1, 0);
