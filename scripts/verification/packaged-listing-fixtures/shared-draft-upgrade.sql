-- 只预置未送审私稿及合成生成成功；选图、共享、编辑、公开与换版都由真实入口执行。
INSERT INTO marketing_workflow_draft(content_id,owner_user_id,current_revision) VALUES
('mwd-17111111-0000-4000-a000-000000000001',103,1),
('mwd-17111111-0000-4000-a000-000000000002',105,1),
('mwd-17111111-0000-4000-a000-000000000003',104,1);
INSERT INTO marketing_workflow_draft_revision(content_id,revision_no,content_hash,draft_json,listing_snapshot_json,created_at)
SELECT content_id,1,REPEAT('b',64),
'{"body":"合成未发草稿","listingSnapshot":{"status":"ON_SALE","sourceRevision":"listing-fixture-v1"},"assetRefs":[]}',
'{"status":"ON_SALE","sourceRevision":"listing-fixture-v1"}',CURRENT_TIMESTAMP
FROM marketing_workflow_draft WHERE content_id LIKE 'mwd-17111111-%';
INSERT INTO marketing_draft_image_batch(batch_id,owner_user_id) VALUES ('17111111-0000-4000-a000-000000000011',103);
INSERT INTO marketing_draft_image_success(batch_id,item_id,image_uuid,image_revision,image_hash) VALUES
('17111111-0000-4000-a000-000000000011','17111111-0000-4000-a000-000000000012',
 '17111111-0000-4000-a000-000000000013',1,REPEAT('c',64));
