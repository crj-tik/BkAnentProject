SELECT IF(
    (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE()
        AND table_name='marketing_case_sim_login_wait' AND
        ((column_name='attempt_id' AND is_nullable='NO' AND character_maximum_length=36)
         OR (column_name='expires_epoch' AND is_nullable='NO' AND data_type='bigint')
         OR (column_name='consumed_at' AND is_nullable='YES' AND datetime_precision=6)))=3
    AND (SELECT COUNT(*) FROM information_schema.table_constraints WHERE constraint_schema=DATABASE()
        AND table_name='marketing_case_sim_login_wait' AND constraint_name IN
        ('PRIMARY','fk_case_sim_login_attempt','ck_case_sim_login_expiry'))=3,
    1,0);
