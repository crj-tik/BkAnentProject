-- 真实复盘绑定同公司/门店正式月报；旧来源与旧共同负责人保留，不猜来源或回填。
ALTER TABLE store_review_matter
  ADD COLUMN company_id BIGINT NULL,
  ADD COLUMN store_org_id BIGINT NULL,
  ADD KEY idx_review_company_store (company_id,store_org_id,store_id,created_at,review_id);
ALTER TABLE store_review_plan_revision
  MODIFY COLUMN owner_actor_id BIGINT NULL,
  MODIFY COLUMN due_at DATETIME(6) NULL;
ALTER TABLE store_review_action
  ADD COLUMN owner_actor_id BIGINT NULL,
  ADD COLUMN due_at DATETIME(6) NULL,
  ADD KEY idx_review_action_owner (owner_actor_id,review_id,action_id);
-- 每次同案复核追加诊断和来源，历史旧来源不猜修订。
ALTER TABLE store_review_evidence
  ADD COLUMN diagnosis_revision INT NULL,
  ADD KEY idx_review_evidence_diagnosis (review_id,diagnosis_revision,evidence_id);
