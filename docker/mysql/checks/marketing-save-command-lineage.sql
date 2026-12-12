SELECT IF(
    (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE()
        AND table_name='marketing_workflow_draft_save_lineage')=11
    AND (SELECT COUNT(*) FROM information_schema.table_constraints WHERE constraint_schema=DATABASE()
        AND table_name='marketing_workflow_draft_save_lineage'
        AND constraint_name IN ('PRIMARY','fk_mwdsl_task','fk_mwdsl_result','fk_mwdsl_revision',
            'ck_mwdsl_org','ck_mwdsl_terminal'))=6,
    1, 0);
