SELECT IF(
    (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE()
        AND table_name='marketing_trade_draft_original_scope')=6
    AND (SELECT COUNT(*) FROM information_schema.table_constraints WHERE constraint_schema=DATABASE()
        AND table_name='marketing_trade_draft_original_scope'
        AND constraint_name IN ('PRIMARY','fk_mtdos_revision','ck_mtdos_scope'))=3,
    1, 0);
