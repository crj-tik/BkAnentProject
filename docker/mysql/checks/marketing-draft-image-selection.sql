SELECT (SELECT COUNT(*) FROM information_schema.tables
        WHERE table_schema='bk_marketing' AND table_name IN ('marketing_draft_image_publication','marketing_draft_image_selection'))=2
    AND (SELECT COUNT(*) FROM information_schema.table_constraints
         WHERE constraint_schema='bk_marketing' AND constraint_type='FOREIGN KEY'
           AND constraint_name IN ('fk_draft_image_publication_origin','fk_draft_image_selection_draft','fk_draft_image_selection_publication'))=3;
