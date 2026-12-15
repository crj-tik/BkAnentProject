SELECT (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE()
       AND table_name='marketing_publication_click_origin')=17
   AND (SELECT COUNT(*) FROM information_schema.table_constraints WHERE constraint_schema=DATABASE()
       AND table_name='marketing_publication_click_origin'
       AND constraint_name IN ('fk_publication_click_origin_task','fk_publication_click_origin_attempt',
                               'uk_publication_click_origin_attempt','chk_publication_click_origin'))=4;
