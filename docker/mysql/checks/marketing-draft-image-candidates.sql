SELECT
    (SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = SCHEMA() AND engine = 'InnoDB'
       AND table_name IN ('marketing_draft_image_batch','marketing_draft_image_success')) = 2
    AND (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = SCHEMA()
       AND ((table_name = 'marketing_draft_image_batch' AND column_name IN
                  ('batch_id','owner_user_id','listing_id','draft_content_id','draft_revision_no','draft_content_hash','created_at'))
         OR (table_name = 'marketing_draft_image_success' AND column_name IN
                  ('batch_id','item_id','image_uuid','image_revision','image_hash','recorded_at')))) = 13
    AND (SELECT COUNT(*) FROM information_schema.table_constraints WHERE table_schema = SCHEMA() AND constraint_type = 'CHECK'
       AND enforced = 'YES' AND constraint_name IN ('ck_mdib_owner','ck_mdib_listing','ck_mdib_origin','ck_mdis_image_revision')) = 4
    AND (SELECT COUNT(*) FROM information_schema.referential_constraints WHERE constraint_schema = SCHEMA()
       AND ((constraint_name = 'fk_mdib_draft_revision' AND table_name = 'marketing_draft_image_batch'
             AND referenced_table_name = 'marketing_workflow_draft_revision')
         OR (constraint_name = 'fk_mdis_batch' AND table_name = 'marketing_draft_image_success'
             AND referenced_table_name = 'marketing_draft_image_batch'))) = 2
    AND (SELECT GROUP_CONCAT(column_name ORDER BY seq_in_index) FROM information_schema.statistics
       WHERE table_schema = SCHEMA() AND table_name = 'marketing_draft_image_batch' AND index_name = 'PRIMARY') = 'batch_id'
    AND (SELECT GROUP_CONCAT(column_name ORDER BY seq_in_index) FROM information_schema.statistics
       WHERE table_schema = SCHEMA() AND table_name = 'marketing_draft_image_success' AND index_name = 'PRIMARY') = 'batch_id,item_id'
    AND (SELECT GROUP_CONCAT(column_name ORDER BY seq_in_index) FROM information_schema.statistics
       WHERE table_schema = SCHEMA() AND table_name = 'marketing_draft_image_success' AND index_name = 'uk_mdis_image'
         AND non_unique = 0) = 'image_uuid';
