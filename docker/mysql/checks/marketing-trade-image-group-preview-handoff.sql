SELECT IF(
    (SELECT COUNT(*) FROM information_schema.columns
     WHERE table_schema=DATABASE() AND table_name='marketing_trade_image_group_preview_handoff')=11
    AND (SELECT COUNT(*) FROM information_schema.table_constraints
         WHERE constraint_schema=DATABASE() AND table_name='marketing_trade_image_group_preview_handoff'
           AND constraint_name IN ('PRIMARY','uq_mtg_preview_actor_request','fk_mtg_preview_confirmation',
                                   'ck_mtg_preview_reviewer','ck_mtg_preview_expiry'))=5,
    1, 0);
