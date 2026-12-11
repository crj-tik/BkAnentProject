SELECT IF(
    (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE()
        AND table_name='marketing_case_first_send_simulation' AND is_nullable='NO' AND
        ((column_name='request_id' AND character_maximum_length=96)
         OR (column_name IN ('attempt_id','decision_id') AND character_maximum_length=36)
         OR (column_name='frozen_hash' AND character_maximum_length=64)
         OR (column_name='outcome' AND character_maximum_length=24)))=5
    AND (SELECT COUNT(*) FROM information_schema.table_constraints WHERE constraint_schema=DATABASE()
        AND table_name='marketing_case_first_send_simulation' AND constraint_name IN
        ('PRIMARY','uk_case_sim_attempt','uk_case_sim_request','fk_case_sim_final','ck_case_sim_outcome'))=5,
    1,0);
