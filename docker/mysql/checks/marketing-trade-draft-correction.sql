SELECT IF(
    (SELECT COUNT(*) FROM information_schema.columns
     WHERE table_schema=DATABASE() AND table_name='marketing_trade_draft_correction')=6
    AND (SELECT COUNT(*) FROM information_schema.table_constraints
         WHERE constraint_schema=DATABASE() AND table_name='marketing_trade_draft_correction'
           AND constraint_name IN ('PRIMARY','uq_trade_draft_correction_finding','fk_trade_draft_correction_edition',
                                   'fk_trade_draft_correction_owner','fk_trade_draft_correction_packet',
                                   'fk_trade_draft_correction_finding','ck_trade_draft_correction_revision'))=7,
    1,0);
