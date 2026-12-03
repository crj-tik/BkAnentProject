SELECT
    (SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='bk_agent'
        AND table_name IN ('agent_supervised_draft_workflow','agent_supervised_draft_command',
            'agent_supervised_draft_exchange')) = 3
    AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema='bk_agent'
        AND table_name='agent_supervised_draft_workflow' AND index_name='uk_supervised_draft_approval'
        AND column_name='approval_id' AND non_unique=0) = 1
    AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema='bk_agent'
        AND table_name='agent_supervised_draft_command' AND index_name='PRIMARY'
        AND column_name IN ('run_id','request_id')) = 2;
