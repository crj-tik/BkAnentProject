SELECT IF(
    (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE()
        AND table_name='marketing_case_body_right' AND
        ((column_name='expires_epoch' AND is_nullable='NO' AND data_type='bigint')
         OR (column_name='body_hash' AND is_nullable='NO' AND character_maximum_length=64)
         OR (column_name='evidence_ref' AND is_nullable='NO' AND character_maximum_length=128)
         OR (column_name='revoked_at' AND is_nullable='YES' AND datetime_precision=6)))=4
    AND (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE()
        AND table_name='marketing_case_final_approval' AND is_nullable='NO' AND
        ((column_name IN ('frozen_hash','body_hash','preview_hash') AND character_maximum_length=64)
         OR (column_name IN ('body_right_id','image_right_id') AND character_maximum_length=36)
         OR (column_name='basis_ref' AND character_maximum_length=100)))=6
    AND (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE()
        AND table_name='marketing_case_image_expiry' AND is_nullable='NO' AND
        ((column_name='right_id' AND character_maximum_length=36)
         OR (column_name='expires_epoch' AND data_type='bigint')))=2
    AND (SELECT COUNT(*) FROM information_schema.table_constraints WHERE constraint_schema=DATABASE()
        AND ((table_name='marketing_case_body_right' AND constraint_name IN
            ('PRIMARY','fk_case_body_channel','ck_case_body_expiry'))
        OR (table_name='marketing_case_image_expiry' AND constraint_name IN
            ('PRIMARY','fk_case_image_expiry_right','ck_case_image_expiry'))
        OR (table_name='marketing_case_final_approval' AND constraint_name IN
            ('PRIMARY','uk_case_final_combination','fk_case_final_body','fk_case_final_channel'))))=10,
    1,0);
