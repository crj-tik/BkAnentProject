SELECT IF(
    (SELECT COUNT(*) FROM information_schema.columns
     WHERE table_schema=DATABASE() AND table_name='marketing_private_image_import')=8
    AND (SELECT COUNT(*) FROM information_schema.table_constraints
         WHERE constraint_schema=DATABASE() AND table_name='marketing_private_image_import'
           AND constraint_name IN ('PRIMARY','uq_mpim_owner_request','uq_mpim_owner_slot',
                                   'ck_mpim_owner_slot','ck_mpim_png_size'))=5,
    1, 0);
