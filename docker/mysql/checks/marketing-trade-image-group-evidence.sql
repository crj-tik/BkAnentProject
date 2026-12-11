SELECT IF(
    (SELECT COUNT(*) FROM information_schema.columns
     WHERE table_schema=DATABASE() AND table_name='marketing_trade_image_group_evidence')=13
    AND (SELECT COUNT(*) FROM information_schema.table_constraints
         WHERE constraint_schema=DATABASE() AND table_name='marketing_trade_image_group_evidence'
           AND constraint_name IN ('PRIMARY','uq_trade_image_group_request','uq_trade_image_group_digest',
                                   'fk_trade_image_group_a','fk_trade_image_group_b','fk_trade_image_group_revision',
                                   'fk_trade_image_group_owner','ck_trade_image_group_pair',
                                   'ck_trade_image_group_a_png','ck_trade_image_group_b_png'))=10,
    1,0);
