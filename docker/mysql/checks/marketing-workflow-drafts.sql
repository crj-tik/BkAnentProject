SELECT
    (SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = SCHEMA() AND engine = 'InnoDB'
       AND table_name IN ('marketing_workflow_draft','marketing_workflow_draft_revision','marketing_workflow_draft_task',
                          'marketing_workflow_draft_receipt','marketing_workflow_draft_audit','marketing_workflow_draft_approval')) = 6
    AND (SELECT COUNT(*) FROM information_schema.table_constraints WHERE table_schema = SCHEMA() AND constraint_type = 'CHECK'
       AND enforced = 'YES' AND constraint_name IN ('ck_mwd_current_revision','ck_mwd_revision_number','ck_mwd_task_stage',
                                                   'ck_mwd_review_lease')) = 4
    AND (SELECT COUNT(*) FROM information_schema.table_constraints WHERE table_schema = SCHEMA() AND constraint_type = 'FOREIGN KEY'
       AND constraint_name IN ('fk_mwd_revision_draft','fk_mwd_receipt_task','fk_mwd_audit_task','fk_mwd_approval_revision',
                               'fk_mwd_approval_task','fk_mwd_approval_decision')) = 6
    AND (SELECT COUNT(*) FROM information_schema.table_constraints WHERE table_schema = SCHEMA() AND constraint_type = 'UNIQUE'
       AND constraint_name IN ('uk_mwd_task_idempotency','uk_mwd_audit_approval','uk_mwd_audit_decision','uk_mwd_audit_dependency',
                               'uk_mwd_approval_revision')) = 5;
