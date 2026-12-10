SELECT IF(
    (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE()
        AND table_name='marketing_trade_draft_return_reason' AND
        ((column_name='decision_id' AND is_nullable='NO' AND character_maximum_length=40)
         OR (column_name='reason' AND is_nullable='NO' AND character_maximum_length=500)))=2
    AND (SELECT COUNT(*) FROM information_schema.table_constraints WHERE constraint_schema=DATABASE()
        AND table_name='marketing_trade_draft_return_reason' AND constraint_name IN
            ('PRIMARY','fk_trade_return_reason_decision','ck_trade_return_reason_not_empty'))=3,
    1,0);
