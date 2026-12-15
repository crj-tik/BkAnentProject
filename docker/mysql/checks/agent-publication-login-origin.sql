SELECT (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE()
       AND table_name='agent_supervised_publication_login_origin')=10
   AND (SELECT COUNT(*) FROM information_schema.table_constraints WHERE constraint_schema=DATABASE()
       AND table_name='agent_supervised_publication_login_origin' AND constraint_type IN ('FOREIGN KEY','CHECK'))=3;
