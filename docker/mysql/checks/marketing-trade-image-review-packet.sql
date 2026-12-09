SELECT IF(
    (SELECT COUNT(*) FROM information_schema.columns
     WHERE table_schema=DATABASE() AND table_name='marketing_trade_image_review_packet')=11
    AND (SELECT COUNT(*) FROM information_schema.table_constraints
         WHERE constraint_schema=DATABASE() AND table_name='marketing_trade_image_review_packet'
           AND constraint_name IN ('PRIMARY','uq_trade_image_review_packet_request','uq_trade_image_review_packet_version',
                                   'fk_trade_image_review_packet_candidate','fk_trade_image_review_packet_revision',
                                   'fk_trade_image_review_packet_owner','ck_trade_image_review_packet_png'))=7,
    1,0);
