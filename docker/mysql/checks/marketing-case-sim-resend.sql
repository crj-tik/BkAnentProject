SELECT IF(
    (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE()
        AND table_name='marketing_case_sim_resend' AND is_nullable='NO' AND
        ((column_name IN ('attempt_id','original_attempt_id','not_sent_evidence_id') AND character_maximum_length=36)
         OR (column_name='request_id' AND character_maximum_length=96)
         OR (column_name='verified_epoch' AND data_type='bigint')
         OR (column_name='outcome' AND character_maximum_length=24)))=6
    AND (SELECT COUNT(*) FROM information_schema.table_constraints WHERE constraint_schema=DATABASE()
        AND table_name='marketing_case_sim_resend' AND constraint_name IN
        ('PRIMARY','uk_case_sim_resend_attempt','uk_case_sim_resend_request','fk_case_sim_resend_original','ck_case_sim_resend_outcome'))=5,
    1,0);
