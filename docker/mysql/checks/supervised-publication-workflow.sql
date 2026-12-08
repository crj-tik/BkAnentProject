SELECT
    (SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='bk_agent'
        AND table_name IN ('agent_supervised_publication_workflow','agent_supervised_publication_command')) = 2
    AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema='bk_agent'
        AND table_name='agent_supervised_publication_command' AND index_name='PRIMARY'
        AND column_name IN ('run_id','request_id')) = 2
    AND (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema='bk_agent'
        AND table_name='agent_supervised_publication_workflow' AND column_name='department_id'
        AND is_nullable='NO') = 1;
