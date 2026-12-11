SELECT IF(
    (SELECT COUNT(*) FROM information_schema.columns
     WHERE table_schema=DATABASE() AND table_name='marketing_trade_image_group_final_approval')=14
    AND (SELECT COUNT(*) FROM information_schema.table_constraints
         WHERE constraint_schema=DATABASE() AND table_name='marketing_trade_image_group_final_approval'
           AND constraint_name IN ('PRIMARY','uq_mtg_final_reviewer_request','uq_mtg_final_combination',
                                   'fk_mtg_final_confirmation','fk_mtg_final_handoff','fk_mtg_final_source',
                                   'fk_mtg_final_body_right','fk_mtg_final_first_right','fk_mtg_final_second_right',
                                   'ck_mtg_final_reviewer'))=10,
    1, 0);
