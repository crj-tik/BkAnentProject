SELECT IF(
    (SELECT COUNT(*) FROM information_schema.columns
     WHERE table_schema=DATABASE() AND table_name='marketing_trade_image_finding')=7
    AND (SELECT COUNT(*) FROM information_schema.table_constraints
         WHERE constraint_schema=DATABASE() AND table_name='marketing_trade_image_finding'
           AND constraint_name IN ('PRIMARY','uq_trade_image_finding_packet','uq_trade_image_finding_request',
                                   'fk_trade_image_finding_packet','ck_trade_image_finding_reason'))=5,
    1,0);
