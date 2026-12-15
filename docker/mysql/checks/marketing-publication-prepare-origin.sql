SELECT (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE()
          AND table_name='marketing_publication_prepare_origin')=13
   AND (SELECT COUNT(*) FROM information_schema.table_constraints WHERE constraint_schema=DATABASE()
          AND table_name='marketing_publication_prepare_origin'
          AND constraint_name IN ('fk_publication_prepare_origin_receipt','chk_publication_prepare_origin'))=2;
