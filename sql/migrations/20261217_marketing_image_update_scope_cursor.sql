-- 仅为原经办和部门的跟版候选建立顺序索引，不回填、不改变稿件或回执。
SET @bk_indexed_cursor_ddl = IF((SELECT COUNT(*) FROM information_schema.statistics
    WHERE table_schema=DATABASE() AND table_name='marketing_publication_plan_image_ref'
      AND index_name='idx_marketing_plan_image_scope_cursor')=0,
    'ALTER TABLE marketing_publication_plan_image_ref ADD INDEX idx_marketing_plan_image_scope_cursor (actor_user_id,department_id,task_id,image_uuid)', 'SELECT 1');
PREPARE bk_indexed_cursor_stmt FROM @bk_indexed_cursor_ddl;
EXECUTE bk_indexed_cursor_stmt;
DEALLOCATE PREPARE bk_indexed_cursor_stmt;

SET @bk_legacy_cursor_ddl = IF((SELECT COUNT(*) FROM information_schema.statistics
    WHERE table_schema=DATABASE() AND table_name='marketing_publication_workflow'
      AND index_name='idx_marketing_workflow_scope_cursor')=0,
    'ALTER TABLE marketing_publication_workflow ADD INDEX idx_marketing_workflow_scope_cursor (actor_user_id,department_id,task_id)', 'SELECT 1');
PREPARE bk_legacy_cursor_stmt FROM @bk_legacy_cursor_ddl;
EXECUTE bk_legacy_cursor_stmt;
DEALLOCATE PREPARE bk_legacy_cursor_stmt;
