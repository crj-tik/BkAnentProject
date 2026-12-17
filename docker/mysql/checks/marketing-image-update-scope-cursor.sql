SELECT IF(
    (SELECT GROUP_CONCAT(column_name ORDER BY seq_in_index) FROM information_schema.statistics
        WHERE table_schema=DATABASE() AND table_name='marketing_publication_plan_image_ref'
          AND index_name='idx_marketing_plan_image_scope_cursor' AND non_unique=1 AND sub_part IS NULL AND collation='A')
        ='actor_user_id,department_id,task_id,image_uuid'
    AND (SELECT GROUP_CONCAT(column_name ORDER BY seq_in_index) FROM information_schema.statistics
        WHERE table_schema=DATABASE() AND table_name='marketing_publication_workflow'
          AND index_name='idx_marketing_workflow_scope_cursor' AND non_unique=1 AND sub_part IS NULL AND collation='A')
        ='actor_user_id,department_id,task_id', 1, 0);
