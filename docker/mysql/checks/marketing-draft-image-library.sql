SELECT (SELECT COUNT(*) FROM information_schema.tables
        WHERE table_schema='bk_marketing' AND table_name IN ('marketing_draft_image_edit',
            'marketing_draft_image_edit_content','marketing_draft_image_share','marketing_draft_image_publication_history'))=4
    AND (SELECT COUNT(*) FROM information_schema.table_constraints
         WHERE constraint_schema='bk_marketing' AND constraint_type='FOREIGN KEY'
           AND constraint_name IN ('fk_mdie_origin','fk_mdiec_edit','fk_mdis_share_publication','fk_mdiph_publication'))=4
    AND (SELECT COUNT(*) FROM information_schema.table_constraints
         WHERE constraint_schema='bk_marketing' AND constraint_type='CHECK' AND enforced='YES'
           AND constraint_name IN ('ck_mdie_revision','ck_mdiec_byte_length','ck_mdis_share_scope','ck_mdiph_revision'))=4
    AND (SELECT COUNT(*) FROM information_schema.columns
         WHERE table_schema='bk_marketing' AND table_name='marketing_draft_image_edit_content'
           AND column_name='png_bytes' AND data_type='mediumblob' AND is_nullable='NO')=1;
