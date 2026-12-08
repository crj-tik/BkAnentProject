SELECT (SELECT COUNT(*) FROM information_schema.columns
        WHERE table_schema='bk_marketing' AND table_name='marketing_reviewed_image_artifact'
          AND column_name IN ('source_hash','rendered_hash','png_bytes'))=3
    AND (SELECT COUNT(*) FROM information_schema.table_constraints
         WHERE constraint_schema='bk_marketing' AND table_name='marketing_reviewed_image_artifact'
           AND constraint_name='fk_reviewed_image_revision' AND constraint_type='FOREIGN KEY')=1;
