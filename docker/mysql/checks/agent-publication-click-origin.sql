SELECT (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE()
       AND table_name='agent_supervised_publication_click_origin')=16
   AND (SELECT COUNT(*) FROM information_schema.table_constraints WHERE constraint_schema=DATABASE()
       AND table_name='agent_supervised_publication_click_origin'
       AND constraint_name IN ('fk_agent_publication_click_command','chk_agent_publication_click_origin',
                               'uk_agent_publication_click_message'))=3;
