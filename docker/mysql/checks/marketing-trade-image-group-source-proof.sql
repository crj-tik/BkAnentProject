SELECT IF(
    (SELECT COUNT(*) FROM information_schema.columns
     WHERE table_schema=DATABASE() AND table_name='marketing_trade_image_group_source_proof')=7
    AND (SELECT COUNT(*) FROM information_schema.table_constraints
         WHERE constraint_schema=DATABASE() AND table_name='marketing_trade_image_group_source_proof'
           AND constraint_name IN ('PRIMARY','uq_mtg_source_actor_request','fk_mtg_source_confirmation','ck_mtg_source_expiry'))=4,
    1, 0);
